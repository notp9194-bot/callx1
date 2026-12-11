package com.callx.app.chat.ui;

import android.content.Context;

/**
 * v1388: process-start warm-up for the chat input bar, meant to run on a BACKGROUND thread (CallxApp).
 *
 * Without it the first chat open of a process drew the 5 mic/send/attach/camera/schedule vector icons
 * (getDrawable + mutate + tint + draw) and read the voice-use flag on the MAIN thread inside ChatIconBarView's
 * constructor / ChatMediaController. IconTintCache is thread-safe and keyed on the resolving Context's night mode,
 * so a miss (e.g. activity night override differs from the app context) only wastes this warm-up - never poisons.
 */
public final class ChatInputPrewarm {
    private ChatInputPrewarm() { }

    public static void run(Context app) {
        try {
            VoiceUsePrefs.usesVoice(app);
            com.callx.app.utils.DraftStore.warm(app);   // v1401: drafts already in memory before the first chat opens
            ChatIconBarView.prewarmIconsStatic(app);
        } catch (Throwable ignored) { /* best-effort */ }
    }
}
