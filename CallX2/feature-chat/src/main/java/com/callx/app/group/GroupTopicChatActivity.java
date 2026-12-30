package com.callx.app.group;

import android.os.Bundle;
import androidx.annotation.NonNull;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.chat.R;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.models.Message;
import com.callx.app.utils.E2eeDecryptExecutor;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.GroupE2EManager;
import com.callx.app.utils.PushNotify;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * GroupTopicChatActivity — Dedicated chat screen for a single Group Topic / Thread.
 *
 * Messages are filtered from the group's messages node by topicId.
 * Sending a message attaches topicId + topicName to the Message object.
 *
 * Features:
 *  - Real-time message stream for this topic only
 *  - Closed topic banner (read-only if non-admin)
 *  - Reply-to support
 *  - Anonymous posting toggle (if group has it enabled)
 *  - Send text messages
 *  - Simple RecyclerView with sent/received bubbles
 *  - Auto-scroll to bottom on new message
 */
public class GroupTopicChatActivity extends AppCompatActivity {

    public static final String EXTRA_GROUP_ID    = "groupId";
    public static final String EXTRA_TOPIC_ID    = "topicId";
    public static final String EXTRA_TOPIC_NAME  = "topicName";
    public static final String EXTRA_TOPIC_EMOJI = "topicEmoji";
    public static final String EXTRA_TOPIC_CLOSED = "topicClosed";

    private String groupId, topicId, topicName, topicEmoji, currentUid, currentName;
    private boolean topicClosed = false;
    private boolean isAdmin     = false;
    private boolean anonymousPostingEnabled = false;
    private boolean postAnonymously = false;

    private RecyclerView rv;
    private EditText etMessage;
    private com.callx.app.chat.ui.ChatDraftController draftController;
    private ImageButton btnSend, btnAnon;
    private TextView tvTopicClosed, tvAnonStatus;
    private View closedBanner;

    private final List<Message> messages = new ArrayList<>();
    private TopicMessageAdapter adapter;
    private DatabaseReference groupMsgRef;
    private ChildEventListener msgListener;
    private AppDatabase db;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    // v1685: sending never waits behind database inserts.
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();
    // v1685: received messages are applied in batches (one DB transaction, one UI pass). Main thread only.
    private final Map<String, Message> pending = new java.util.LinkedHashMap<>();
    private boolean pendingScroll;
    private final Runnable flush = this::flushPending;
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    // v1684: topic text uses the SAME group Sender Key as the main group chat.
    private GroupE2EManager e2e;
    private Runnable stopKeyListener;
    private com.callx.app.utils.GroupPerfProbe probe; // v1687 temporary timing
    private GroupE2EManager.SenderKeyHealedListener healedListener;
    /** Messages still waiting for a key: id -> {senderId, envelope}. */
    private final Map<String, String[]> waiting = new java.util.concurrent.ConcurrentHashMap<>();
    private long myJoinedAt; // 0 = original member / unknown

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Load the drafts file on IO while the layout inflates (restoreTopicDraft reads it synchronously).
        com.callx.app.chat.ui.ChatDraftController.warm(this);
        setContentView(R.layout.activity_group_topic_chat);

        groupId   = getIntent().getStringExtra(EXTRA_GROUP_ID);
        topicId   = getIntent().getStringExtra(EXTRA_TOPIC_ID);
        topicName = getIntent().getStringExtra(EXTRA_TOPIC_NAME);
        topicEmoji = getIntent().getStringExtra(EXTRA_TOPIC_EMOJI);
        topicClosed = getIntent().getBooleanExtra(EXTRA_TOPIC_CLOSED, false);

        if (groupId == null || topicId == null || FirebaseAuth.getInstance().getCurrentUser() == null) {
            finish(); return;
        }
        currentUid  = FirebaseUtils.getCurrentUid();
        currentName = FirebaseAuth.getInstance().getCurrentUser().getDisplayName();
        if (currentName == null) currentName = "User";

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            String emoji = TextUtils.isEmpty(topicEmoji) ? "💬" : topicEmoji;
            getSupportActionBar().setTitle(emoji + " " + topicName);
        }

        rv          = findViewById(R.id.rv_topic_messages);
        etMessage   = findViewById(R.id.et_message);
        btnSend     = findViewById(R.id.btn_send);
        btnAnon     = findViewById(R.id.btn_anon);
        closedBanner = findViewById(R.id.banner_topic_closed);
        tvAnonStatus = findViewById(R.id.tv_anon_status);

        adapter = new TopicMessageAdapter(currentUid);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(adapter);

        groupMsgRef = FirebaseUtils.getGroupMessagesRef(groupId);
        db = AppDatabase.getInstance(getApplicationContext());

        checkAdminStatus();
        loadAnonymousSetting();
        setupSendButton();
        restoreTopicDraft();
        probe = new com.callx.app.utils.GroupPerfProbe(this, "Topic open");
        setupE2E();
        loadJoinedAtThenListen();
        updateClosedBanner();
    }

    private void checkAdminStatus() {
        FirebaseUtils.getGroupsRef().child(groupId).child("admins").child(currentUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        isAdmin = Boolean.TRUE.equals(snap.getValue(Boolean.class));
                        updateClosedBanner();
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
    }

    private void loadAnonymousSetting() {
        FirebaseUtils.getGroupsRef().child(groupId).child("groupSettings")
                .child("anonymousPostingEnabled")
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        Boolean val = snap.getValue(Boolean.class);
                        anonymousPostingEnabled = Boolean.TRUE.equals(val);
                        btnAnon.setVisibility(anonymousPostingEnabled ? View.VISIBLE : View.GONE);
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
    }

    private void updateClosedBanner() {
        boolean canPost = !topicClosed || isAdmin;
        if (closedBanner != null)
            closedBanner.setVisibility(topicClosed ? View.VISIBLE : View.GONE);
        etMessage.setEnabled(canPost);
        btnSend.setEnabled(canPost);
        if (!canPost) {
            etMessage.setHint("This topic is closed");
        }
    }

    private void setupSendButton() {
        btnSend.setOnClickListener(v -> sendMessage());
        etMessage.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN) {
                sendMessage(); return true;
            }
            return false;
        });
        btnAnon.setOnClickListener(v -> {
            postAnonymously = !postAnonymously;
            btnAnon.setAlpha(postAnonymously ? 1.0f : 0.4f);
            tvAnonStatus.setVisibility(postAnonymously ? View.VISIBLE : View.GONE);
            Toast.makeText(this, postAnonymously ? "Posting anonymously" : "Posting as yourself", Toast.LENGTH_SHORT).show();
        });
    }

    /** Keys first: distribute ours, import others, and retry stuck rows when a key arrives. */
    private void setupE2E() {
        e2e = GroupE2EManager.getInstance(this);
        e2e.ensureGroupCrypto(groupId, currentUid, null);
        healedListener = (gid, fromUid) -> {
            if (!groupId.equals(gid)) return;
            for (Map.Entry<String, String[]> entry : waiting.entrySet()) {
                if (fromUid.equals(entry.getValue()[0])) retryDecrypt(entry.getKey(), entry.getValue());
            }
        };
        e2e.addSenderKeyHealedListener(healedListener);
        stopKeyListener = e2e.listenForIncomingSenderKeys(groupId, currentUid);
    }

    private void retryDecrypt(String id, String[] info) {
        E2eeDecryptExecutor.execute(info[0], () -> {
            String plain = e2e.peekGroupMessage(info[1], groupId, info[0], id);
            if (GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(plain)) return;
            waiting.remove(id);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                dbExecutor.execute(() -> db.messageDao().updateTextSilently(id, plain));
                int i = findMessage(id);
                if (i >= 0) {
                    messages.get(i).text = plain;
                    adapter.notifyItemChanged(i);
                }
            });
        });
    }

    /** Same pre-join rule (and cached value) as GroupChatActivity. */
    private void loadJoinedAtThenListen() {
        final android.content.SharedPreferences prefs = getSharedPreferences("group_joined_at", MODE_PRIVATE);
        final String key = currentUid + "_" + groupId;
        final long cached = prefs.getLong(key, -1L);
        if (cached >= 0) { myJoinedAt = cached; listenMessages(); return; }
        FirebaseUtils.getGroupMembersRef(groupId).child(currentUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        if (isDestroyed()) return;
                        Object v = snap.child("joinedAt").getValue();
                        if (v == null) v = snap.child("addedAt").getValue();
                        myJoinedAt = v instanceof Number ? ((Number) v).longValue() : 0L;
                        prefs.edit().putLong(key, myJoinedAt).apply();
                        listenMessages();
                    }
                    @Override public void onCancelled(DatabaseError e) {
                        if (!isDestroyed()) listenMessages();
                    }
                });
    }

    /** Decrypts off the main thread (in sender order), then stores and shows the plain message. */
    private void receive(Message m, boolean scrollToEnd) {
        E2eeDecryptExecutor.execute(m.senderId, () -> {
            final long t0 = System.nanoTime();
            if (GroupE2EManager.isEncrypted(m.text)) {
                final String wire = m.text;
                if (currentUid.equals(m.senderId)) {
                    String own = e2e.takeOwnPlaintext(m.id);
                    m.text = own != null ? own : "🔒 Sent message";
                } else {
                    m.text = e2e.peekGroupMessage(wire, groupId, m.senderId, m.id);
                    boolean stuck = GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(m.text);
                    boolean unreadable = stuck || GroupE2EManager.DECRYPT_FAILED_MARKER.equals(m.text);
                    // sent before we joined and cannot be opened: do not show it (60s clock skew)
                    if (unreadable && myJoinedAt > 0 && m.timestamp != null
                            && m.timestamp < myJoinedAt - 60_000L) return;
                    if (stuck) waiting.put(m.id, new String[]{m.senderId, wire});
                }
            }
            probe.decrypted(t0);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (pending.isEmpty()) uiHandler.postDelayed(flush, 60);
                pending.put(m.id, m); // a newer snapshot of the same message replaces the older one
                pendingScroll |= scrollToEnd;
            });
        });
    }

    private void flushPending() {
        if (isDestroyed() || pending.isEmpty()) return;
        final List<Message> batch = new ArrayList<>(pending.values());
        final boolean scroll = pendingScroll;
        pending.clear();
        pendingScroll = false;
        probe.mark("First batch shown");

        dbExecutor.execute(() -> db.runInTransaction(() -> {
            for (Message m : batch) {
                db.messageDao().insertMessage(com.callx.app.utils.MessageEntityMapper.fromModel(m, groupId));
            }
        }));

        if (batch.size() == 1) {
            upsertMessage(batch.get(0), scroll);
            return;
        }
        for (Message m : batch) {
            int i = findMessage(m.id);
            if (i >= 0) messages.set(i, m);
            else messages.add(insertionIndex(m), m);
        }
        adapter.notifyDataSetChanged();
        if (scroll) rv.scrollToPosition(messages.size() - 1);
    }

    private void listenMessages() {
        loadCachedMessages();
        msgListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot snap, String prev) {
                Message m = snap.getValue(Message.class);
                if (m == null) return;
                if (m.id == null) m.id = snap.getKey();
                if (topicId.equals(m.topicId)) {
                    m.isGroup = true;
                    receive(m, true);
                }
            }
            @Override public void onChildChanged(DataSnapshot snap, String prev) {
                Message m = snap.getValue(Message.class);
                if (m == null) return;
                if (m.id == null) m.id = snap.getKey();
                if (!topicId.equals(m.topicId)) return;
                m.isGroup = true;
                receive(m, false);
            }
            @Override public void onChildRemoved(DataSnapshot snap) {
                String messageId = snap.getKey();
                if (messageId == null) return;
                flushPending(); // so a waiting copy cannot bring the deleted message back
                dbExecutor.execute(() -> db.messageDao().softDelete(messageId));
                int index = findMessage(messageId);
                if (index >= 0) {
                    messages.get(index).deleted = true;
                    messages.get(index).text = "";
                    adapter.notifyItemChanged(index);
                }
            }
            @Override public void onChildMoved(DataSnapshot snap, String prev) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        groupMsgRef.orderByChild("topicId").equalTo(topicId)
                .limitToLast(100)
                .addChildEventListener(msgListener);
    }

    private void loadCachedMessages() {
        dbExecutor.execute(() -> {
            List<MessageEntity> cached = db.messageDao()
                    .getTopicMessages(groupId, topicId, 100);
            List<Message> models = new ArrayList<>(cached.size());
            for (MessageEntity entity : cached) {
                Message model = com.callx.app.utils.MessageEntityMapper.toModel(entity);
                if (model != null) {
                    model.isGroup = true;
                    models.add(model);
                }
            }
            runOnUiThread(() -> {
                for (Message model : models) {
                    if (findMessage(model.id) < 0) {
                        messages.add(insertionIndex(model), model);
                    }
                }
                if (!models.isEmpty()) {
                    adapter.notifyDataSetChanged();
                    rv.scrollToPosition(messages.size() - 1);
                }
            });
        });
    }

    private void persistMessage(Message message) {
        if (message == null || message.id == null) return;
        dbExecutor.execute(() -> db.messageDao().insertMessage(
                com.callx.app.utils.MessageEntityMapper.fromModel(message, groupId)));
    }

    private int findMessage(String messageId) {
        if (messageId == null) return -1;
        for (int i = 0; i < messages.size(); i++) {
            Message item = messages.get(i);
            if (messageId.equals(item.id) || messageId.equals(item.messageId)) return i;
        }
        return -1;
    }

    private void upsertMessage(Message message, boolean scrollToEnd) {
        int existing = findMessage(message.id != null ? message.id : message.messageId);
        if (existing >= 0) {
            messages.set(existing, message);
            adapter.notifyItemChanged(existing);
        } else {
            int insertAt = insertionIndex(message);
            messages.add(insertAt, message);
            adapter.notifyItemInserted(insertAt);
        }
        if (scrollToEnd && !messages.isEmpty()) {
            rv.scrollToPosition(messages.size() - 1);
        }
    }

    private int insertionIndex(Message message) {
        long timestamp = message.timestamp != null ? message.timestamp : 0L;
        for (int i = 0; i < messages.size(); i++) {
            Message existing = messages.get(i);
            long existingTimestamp = existing.timestamp != null ? existing.timestamp : 0L;
            if (existingTimestamp > timestamp) return i;
        }
        return messages.size();
    }

    private void sendMessage() {
        String text = etMessage.getText().toString().trim();
        if (TextUtils.isEmpty(text)) return;
        if (topicClosed && !isAdmin) {
            Toast.makeText(this, "This topic is closed", Toast.LENGTH_SHORT).show();
            return;
        }
        etMessage.setText("");
        if (draftController != null) draftController.clear();
        Message m     = new Message();
        m.senderId    = currentUid;
        m.senderName  = postAnonymously ? "Anonymous" : currentName;
        m.senderPhoto = postAnonymously ? null : (FirebaseAuth.getInstance().getCurrentUser().getPhotoUrl() != null
                ? FirebaseAuth.getInstance().getCurrentUser().getPhotoUrl().toString() : null);
        m.isAnonymous = postAnonymously;
        m.text        = text;
        m.type        = "text";
        m.topicId     = topicId;
        m.topicName   = topicName;
        m.isGroup     = true;
        m.timestamp   = System.currentTimeMillis();
        m.status      = "sent";

        DatabaseReference ref = groupMsgRef.push();
        m.id = m.messageId = ref.getKey();
        // Encrypt on the background thread. On failure nothing is sent in plaintext: the text goes back
        // into the box and the reason is shown.
        sendExecutor.execute(() -> {
            String wire = null;
            String error = null;
            try {
                wire = e2e.encryptGroupMessage(text, groupId);
                e2e.cacheOwnPlaintext(m.id, text); // before setValue: the local echo arrives at once
            } catch (Exception ex) {
                error = String.valueOf(ex);
            }
            final String sealed = wire;
            final String reason = error;
            runOnUiThread(() -> {
                if (sealed == null) {
                    if (isFinishing() || isDestroyed()) return;
                    etMessage.setText(text);
                    new AlertDialog.Builder(this).setTitle("Encryption failed")
                            .setMessage(reason).setPositiveButton("OK", null).show();
                    return;
                }
                m.text = sealed;          // only ciphertext goes to Firebase
                ref.setValue(m);
                m.text = text;            // Room and the bubble keep plaintext
                if (isDestroyed()) return;
                persistMessage(m);
                upsertMessage(m, true);
                updateTopicSummary(m);
            });
        });
    }

    private void updateTopicSummary(Message m) {

        // Bump topic's lastMessage + messageCount
        Map<String, Object> topicUpdates = new HashMap<>();
        topicUpdates.put("lastMessage", "🔒 Message"); // v1684: the preview must not leak the plaintext
        topicUpdates.put("lastMessageAt", m.timestamp);
        topicUpdates.put("lastSenderName", m.senderName);
        FirebaseUtils.getGroupsRef().child(groupId).child("topics")
                .child(topicId).updateChildren(topicUpdates);
        FirebaseUtils.getGroupsRef().child(groupId).child("topics")
                .child(topicId).child("messageCount")
                .runTransaction(new Transaction.Handler() {
                    @NonNull @Override public Transaction.Result doTransaction(@NonNull MutableData d) {
                        Long count = d.getValue(Long.class);
                        d.setValue(count == null ? 1 : count + 1);
                        return Transaction.success(d);
                    }
                    @Override public void onComplete(DatabaseError e, boolean committed, DataSnapshot s) {}
                });
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveTopicDraft();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // onPause already flushed; this is a no-op unless the text changed after it (unchanged-skip, no I/O).
        saveTopicDraft();
        if (draftController != null) draftController.release();
        if (msgListener != null) groupMsgRef.removeEventListener(msgListener);
        if (stopKeyListener != null) stopKeyListener.run();
        if (healedListener != null) e2e.removeSenderKeyHealedListener(healedListener);
        uiHandler.removeCallbacks(flush);
        sendExecutor.shutdown();
        dbExecutor.shutdown();
    }

    // ── Draft persistence (SharedPreferences-backed — see DraftStore) ──────
    private String topicDraftKey() {
        return "topic_" + groupId + "_" + topicId;
    }

    /** Pause / destroy flush. No String copy and no store write when the field still equals the stored draft. */
    private void saveTopicDraft() {
        if (draftController != null) draftController.flush();
    }

    private void restoreTopicDraft() {
        if (etMessage == null) return;
        draftController = new com.callx.app.chat.ui.ChatDraftController(this, topicDraftKey(), etMessage);
        // Plain EditText (no composer watcher / capsule): restore() is one read + setText + setSelection.
        draftController.restore(null, null, null);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) { onBackPressed(); return true; }
        return super.onOptionsItemSelected(item);
    }

    // ── Inline adapter ────────────────────────────────────────────────────
    // Text + deleted messages MessageBubbleCanvasView (Canvas) se render hote
    // hain — 1:1/group chat jaisa hi bubble. Baaki types (topic chat me abhi
    // sirf text bhejte hain, par purane/unknown data ke liye) XML fallback.
    private class TopicMessageAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final int VIEW_SENT = 0, VIEW_RECV = 1,
                VIEW_CANVAS_SENT = 2, VIEW_CANVAS_RECV = 3;
        private final String myUid;
        TopicMessageAdapter(String uid) { myUid = uid; }

        private boolean isSentByMe(Message m) {
            return myUid.equals(m.senderId) && !Boolean.TRUE.equals(m.isAnonymous);
        }

        private boolean isCanvasEligible(Message m) {
            if (Boolean.TRUE.equals(m.deleted)) return true;
            return m.type == null || "text".equals(m.type);
        }

        @Override public int getItemViewType(int pos) {
            Message m = messages.get(pos);
            boolean sent = isSentByMe(m);
            if (isCanvasEligible(m)) return sent ? VIEW_CANVAS_SENT : VIEW_CANVAS_RECV;
            return sent ? VIEW_SENT : VIEW_RECV;
        }

        @NonNull @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == VIEW_CANVAS_SENT || viewType == VIEW_CANVAS_RECV) {
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv =
                        new com.callx.app.conversation.canvas.MessageBubbleCanvasView(parent.getContext());
                cv.setLayoutParams(new RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT));
                cv.setSaveEnabled(false);
                return new CanvasVH(cv);
            }
            int layout = viewType == VIEW_SENT
                    ? R.layout.item_message_sent : R.layout.item_message_received;
            View v = LayoutInflater.from(parent.getContext()).inflate(layout, parent, false);
            return new VH(v);
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            Message m = messages.get(pos);
            if (h instanceof CanvasVH) ((CanvasVH) h).bind(m);
            else ((VH) h).bind(m);
        }

        @Override public int getItemCount() { return messages.size(); }

        private String timeOf(Message m) {
            if (m.timestamp == null || m.timestamp <= 0) return "";
            return new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                    .format(new java.util.Date(m.timestamp));
        }

        class CanvasVH extends RecyclerView.ViewHolder {
            final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv;
            CanvasVH(com.callx.app.conversation.canvas.MessageBubbleCanvasView v) {
                super(v);
                cv = v;
            }
            void bind(Message m) {
                final boolean sent = isSentByMe(m);
                final boolean deleted = Boolean.TRUE.equals(m.deleted);
                final boolean isRead = "read".equals(m.status);
                final boolean isDelivered = isRead || "delivered".equals(m.status);
                String timeStr = timeOf(m);
                if (Boolean.TRUE.equals(m.edited)) timeStr = timeStr + "  \u270F\uFE0F edited";
                cv.setEdited(Boolean.TRUE.equals(m.edited) && !deleted);

                String text;
                if (deleted) {
                    text = sent ? "You deleted this message" : "This message was deleted";
                } else {
                    text = m.text != null ? m.text : "";
                    if (com.callx.app.utils.SpoilerTextHelper.hasSpoiler(text)) {
                        text = com.callx.app.utils.SpoilerTextHelper.stripMarkers(text);
                    }
                }
                cv.bind(text, timeStr, sent, isRead, isDelivered);
                cv.setDeletedStyle(deleted);
                cv.setQuickForwardVisible(false);
                cv.setTextExpanded(false);
                cv.setReadMoreListener(null);

                // Sender name: sirf received bubbles pe (sent pe clear — recycled view).
                cv.setGroupSenderAvatarVisible(false);
                if (sent) {
                    cv.clearGroupSender();
                } else {
                    boolean anon = Boolean.TRUE.equals(m.isAnonymous);
                    String name = anon ? "Anonymous" : m.senderName;
                    // Anonymous ke liye uid pass nahi — color se identity leak na ho.
                    cv.setGroupSender(name, anon ? null : m.senderId);
                }
            }
        }

        class VH extends RecyclerView.ViewHolder {
            TextView tvText, tvSender, tvTime;
            VH(View v) {
                super(v);
                tvText   = v.findViewById(R.id.tv_message);
                tvSender = v.findViewById(R.id.tv_sender_name);
                tvTime   = v.findViewById(R.id.tv_time);
            }
            void bind(Message m) {
                if (tvText   != null) tvText.setText(m.text);
                if (tvSender != null) {
                    tvSender.setText(Boolean.TRUE.equals(m.isAnonymous) ? "Anonymous" : m.senderName);
                    tvSender.setVisibility(View.VISIBLE);
                }
                if (tvTime != null && m.timestamp != null && m.timestamp > 0) {
                    tvTime.setText(timeOf(m));
                }
            }
        }
    }
}
