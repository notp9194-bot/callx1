package com.callx.app.group;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;

import com.callx.app.chat.R;
import com.callx.app.conversation.info.MaxHeightRecyclerView;
import com.callx.app.models.User;
import com.callx.app.utils.FirebaseUtils;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.button.MaterialButton;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * AddGroupMembersBottomSheet — replaces GroupInfoActivity's old "Add Member"
 * flow (a raw EditText where an admin had to type a stranger's exact
 * CallX ID/UID). Matches WhatsApp's actual "Add participants" behavior:
 *
 *  - Picks from your own contacts (people you already know on the app),
 *    never by hand-typed ID — you can't add someone whose UID you don't
 *    have memorized, same as WhatsApp only offers your phone contacts.
 *  - Multi-select with checkboxes (MemberSelectAdapter, already used by
 *    NewGroupActivity's own contact picker) — add several people in one
 *    go instead of one round-trip dialog per person.
 *  - People already in the group are filtered out of the list entirely,
 *    so there's nothing to accidentally re-add.
 *  - A live search box narrows the contact list by name.
 *  - One combined system message for the whole batch ("You added Aman,
 *    Priya and 2 others"), the way WhatsApp posts a single group-events
 *    line instead of one line per person added.
 */
public class AddGroupMembersBottomSheet extends BottomSheetDialogFragment {

    public static final String TAG = "AddGroupMembersBottomSheet";
    private static final String ARG_GROUP_ID = "groupId";
    private static final String ARG_EXCLUDED = "excludedUids";

    /** Implemented by GroupInfoActivity to refresh its member list/UI once the batch add lands. */
    public interface Listener {
        /** v1332: addedPhotos is parallel to addedUids ("" when a contact has none) — already on hand, so no extra read for the event-chip avatar. */
        void onMembersAdded(List<String> addedUids, List<String> addedNames, List<String> addedPhotos);
    }

    private Listener listener;
    private String groupId;
    private final List<User> allContacts = new ArrayList<>();
    private final List<User> visibleContacts = new ArrayList<>();
    private final Set<String> selectedUids = new HashSet<>();
    private MemberSelectAdapter adapter;

    public static AddGroupMembersBottomSheet newInstance(String groupId, ArrayList<String> excludedUids) {
        AddGroupMembersBottomSheet sheet = new AddGroupMembersBottomSheet();
        Bundle args = new Bundle();
        args.putString(ARG_GROUP_ID, groupId);
        args.putStringArrayList(ARG_EXCLUDED, excludedUids);
        sheet.setArguments(args);
        return sheet;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                              @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.bottom_sheet_add_members, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        groupId = getArguments() != null ? getArguments().getString(ARG_GROUP_ID) : null;
        ArrayList<String> excluded = getArguments() != null
                ? getArguments().getStringArrayList(ARG_EXCLUDED) : new ArrayList<>();
        Set<String> excludedSet = new HashSet<>(excluded != null ? excluded : new ArrayList<>());

        v.findViewById(R.id.iv_add_members_close).setOnClickListener(x -> dismiss());

        MaxHeightRecyclerView rv = v.findViewById(R.id.rv_add_members);
        ProgressBar progress = v.findViewById(R.id.progress_add_members);
        TextView tvEmpty = v.findViewById(R.id.tv_no_contacts);
        MaterialButton btnConfirm = v.findViewById(R.id.btn_add_members_confirm);
        EditText etSearch = v.findViewById(R.id.et_search_contacts);

        rv.setMaxHeightPx((int) (getResources().getDisplayMetrics().heightPixels * 0.5f));
        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new MemberSelectAdapter(visibleContacts, selectedUids);
        // BUG FIX: the confirm button used to be refreshed only from onBindViewHolder, but ticking a
        // checkbox never rebinds a row — so "Add" stayed disabled forever and nobody could be added.
        // Now the adapter reports every check/uncheck and the button follows the live count.
        adapter.setOnSelectionChanged(() -> updateConfirmButton(btnConfirm));
        rv.setAdapter(adapter);
        rv.setItemAnimator(null);   // checkbox toggles / filter swaps need no item animation

        String currentUid = FirebaseUtils.getCurrentUid();
        FirebaseUtils.getContactsRef(currentUid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                if (!isAdded()) return;
                allContacts.clear();
                for (DataSnapshot c : snap.getChildren()) {
                    User u;
                    try { u = c.getValue(User.class); } catch (Exception bad) { continue; }   // one malformed row must not kill the list
                    if (u == null) continue;
                    if (u.uid == null) u.uid = c.getKey();
                    if (u.uid == null || excludedSet.contains(u.uid) || u.uid.equals(currentUid)) continue;
                    allContacts.add(u);
                }
                applyFilter(etSearch.getText().toString());
                progress.setVisibility(View.GONE);
                if (allContacts.isEmpty()) {
                    tvEmpty.setVisibility(View.VISIBLE);
                } else {
                    rv.setVisibility(View.VISIBLE);
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError error) {
                if (!isAdded()) return;
                progress.setVisibility(View.GONE);
                tvEmpty.setText("Couldn't load contacts");
                tvEmpty.setVisibility(View.VISIBLE);
            }
        });

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { applyFilter(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });

        btnConfirm.setOnClickListener(x -> confirmAdd(btnConfirm));
        updateConfirmButton(btnConfirm);
    }

    private void applyFilter(String query) {
        visibleContacts.clear();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.getDefault());
        for (User u : allContacts) {
            String name = u.name != null ? u.name.toLowerCase(Locale.getDefault()) : "";
            if (q.isEmpty() || name.contains(q)) visibleContacts.add(u);
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void updateConfirmButton(MaterialButton btn) {
        int count = selectedUids.size();
        btn.setEnabled(count > 0);
        btn.setText(count == 0 ? "Add" : "Add (" + count + ")");
    }

    private void confirmAdd(MaterialButton btnConfirm) {
        if (selectedUids.isEmpty() || groupId == null) return;
        btnConfirm.setEnabled(false);
        btnConfirm.setText("Adding...");

        List<String> addedUids = new ArrayList<>();
        List<String> addedNames = new ArrayList<>();
        List<String> addedPhotos = new ArrayList<>();
        for (User u : allContacts) {
            if (selectedUids.contains(u.uid)) {
                addedUids.add(u.uid);
                addedPhotos.add(u.photoUrl != null && !u.photoUrl.isEmpty() ? u.photoUrl : (u.thumbUrl != null ? u.thumbUrl : ""));
                addedNames.add(u.name != null && !u.name.isEmpty() ? u.name : "Member");
            }
        }

        // ONE atomic multi-path update (was 2 writes per person): members/{uid} + userGroups/{uid}/{gid}
        // land together or not at all, in a single round-trip, and the real result decides the UI.
        final long now = System.currentTimeMillis();
        final java.util.Map<String, Object> updates = new java.util.HashMap<>();
        for (int i = 0; i < addedUids.size(); i++) {
            final String uid = addedUids.get(i);
            final java.util.Map<String, Object> memberData = new java.util.HashMap<>(4);
            memberData.put("name", addedNames.get(i));
            memberData.put("role", "member");
            memberData.put("addedAt", now);
            memberData.put("joinedAt", now); // v1683: same field as invite join and request approval
            updates.put("groups/" + groupId + "/members/" + uid, memberData);
            updates.put("userGroups/" + uid + "/" + groupId, true);
        }
        FirebaseUtils.db().getReference().updateChildren(updates).addOnCompleteListener(t -> {
            if (t.isSuccessful()) {
                onBatchAddComplete(addedUids, addedNames, addedPhotos);   // listener still fires if the sheet was closed meanwhile
            } else if (isAdded()) {
                final Exception e = t.getException();
                Toast.makeText(requireContext(),
                        "Couldn't add participants" + (e != null && e.getMessage() != null ? ": " + e.getMessage() : ""),
                        Toast.LENGTH_LONG).show();
                updateConfirmButton(btnConfirm);   // back to "Add (n)" so it can be retried
            }
        });
    }

    private void onBatchAddComplete(List<String> addedUids, List<String> addedNames, List<String> addedPhotos) {
        if (listener != null) listener.onMembersAdded(addedUids, addedNames, addedPhotos);
        if (getContext() != null) {
            Toast.makeText(getContext(),
                    addedNames.size() == 1 ? addedNames.get(0) + " added"
                            : addedNames.size() + " participants added",
                    Toast.LENGTH_SHORT).show();
        }
        dismissAllowingStateLoss();
    }
}
