package com.callx.app.chat.reply;

import androidx.annotation.Nullable;
import com.callx.app.models.Message;

/**
 * ReplyStateManager — Single source of truth for the active reply state.
 *
 * Responsibilities:
 *   • Hold the currently-being-replied-to Message
 *   • Null-safe access to the active message
 * (v1484: the unused preview-text / thumb-url / display-name / validation helpers - hardcoded English +
 *  emoji, superseded by ReplyPreviewBinder - were removed.)
 */
public class ReplyStateManager {

    private Message activeReplyMessage = null;

    /** Activate a reply to the given message. */
    public void setActive(Message message) {
        this.activeReplyMessage = message;
    }

    /** Clear the active reply. */
    public void clear() {
        this.activeReplyMessage = null;
    }

    /** Returns the active reply message or null. */
    @Nullable
    public Message getActive() {
        return activeReplyMessage;
    }

    /** True if there is an active reply. */
    public boolean hasActive() {
        return activeReplyMessage != null;
    }
}
