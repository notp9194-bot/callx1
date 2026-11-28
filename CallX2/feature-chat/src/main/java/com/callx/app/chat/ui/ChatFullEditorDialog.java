package com.callx.app.chat.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.callx.app.chat.R;

/**
 * v955: full-screen editor for long messages. Opened from the input capsule's expand button
 * (shown once the message passes {@link ChatInputBarContainer#MAX_CAPSULE_LINES} lines).
 *
 * <p>PERF: built lazily on first open and then cached by the capsule; the capsule's EditText is only
 * touched when the dialog opens (text copied in) and closes (text copied back) — no per-keystroke
 * sync, no TextWatcher on the main input.</p>
 *
 * <p>Send does NOT re-implement sending: the text is written back to the capsule's EditText and the
 * existing send click (reply, mentions, encryption, "send as .txt" prompt …) is fired, so 1:1 and
 * group chats behave exactly as before.</p>
 */
final class ChatFullEditorDialog {

    private final Context context;
    private Dialog dialog;
    private EditText edit;
    private View sendBtn;

    private EditText source;
    private Runnable sendAction;
    private boolean sendOnDismiss;

    ChatFullEditorDialog(@NonNull Context context) { this.context = context; }

    void show(@NonNull EditText src, int accentColor, @NonNull Runnable send) {
        source = src;
        sendAction = send;
        sendOnDismiss = false;
        if (dialog == null) build();

        edit.setFilters(src.getFilters());          // same maxLength as the capsule
        edit.setText(src.getText().toString());     // plain copy: never share span watchers between TextViews
        edit.setSelection(edit.length());
        sendBtn.setBackgroundTintList(ColorStateList.valueOf(accentColor));
        dialog.show();
        edit.requestFocus();
    }

    /** Called when the capsule is detached — never leak the window. */
    void dismissQuietly() {
        if (dialog != null && dialog.isShowing()) {
            source = null;   // skip write-back, view is going away
            dialog.dismiss();
        }
    }

    private void build() {
        dialog = new Dialog(context, R.style.ChatFullEditorDialog);
        dialog.setContentView(R.layout.dialog_chat_full_editor);
        final Window window = dialog.getWindow();
        final View root = dialog.findViewById(R.id.full_editor_root);
        edit = dialog.findViewById(R.id.et_full_editor);
        sendBtn = dialog.findViewById(R.id.btn_full_editor_send);

        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            WindowCompat.setDecorFitsSystemWindows(window, false);
            final int bg = ContextCompat.getColor(context, R.color.chat_input_bar_bg);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            androidx.core.view.WindowInsetsControllerCompat c =
                    WindowCompat.getInsetsController(window, root);
            boolean lightBg = ColorUtils.calculateLuminance(bg) > 0.5;
            c.setAppearanceLightStatusBars(lightBg);
            c.setAppearanceLightNavigationBars(lightBg);
        }

        // Keep the text + send button clear of the status bar / nav bar / keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            v.setPadding(0, i.top, 0, i.bottom);
            return insets;
        });

        dialog.findViewById(R.id.btn_full_editor_collapse).setOnClickListener(v -> dialog.dismiss());
        sendBtn.setOnClickListener(v -> {
            sendOnDismiss = true;
            dialog.dismiss();
        });

        // Single exit path (collapse button, system back, send): copy text back once, then optionally send.
        dialog.setOnDismissListener(d -> {
            final EditText src = source;
            if (src == null) return;
            final String text = edit.getText().toString();
            if (!text.contentEquals(src.getText())) src.setText(text);
            src.setSelection(src.length());
            if (sendOnDismiss && sendAction != null) {
                final Runnable send = sendAction;
                // post: let the capsule's watchers (send icon state etc.) settle first.
                src.post(send);
            }
            sendOnDismiss = false;
        });
    }
}
