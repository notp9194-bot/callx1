package com.callx.app.utils;

import android.app.Activity;
import android.content.Intent;

import java.util.ArrayDeque;
import java.util.List;

/**
 * External share (system share sheet -> CallX): shared constants + the queue used when the user
 * picks several chats. Every chat screen sends its own copy and then opens the next one; the
 * earlier screens stay in the back stack, so their uploads keep running. Main thread only.
 */
public final class ShareDispatch {
    public static final String EXTRA_URIS = "shareUris";
    public static final String EXTRA_TEXT = "shareText";
    public static final String EXTRA_CAPTION = "shareCaption";
    /** Text put in the chat's input box; the user taps send there. */
    public static final String EXTRA_DRAFT = "shareDraft";
    /** Receiver -> picker: the sender's original streams (not yet copied) and their MIME hint. */
    public static final String EXTRA_SOURCES = "shareSources";
    public static final String EXTRA_TYPE = "shareType";
    /** "u:<uid>" or "g:<groupId>" — chat tapped directly in the share sheet (Direct Share). */
    public static final String EXTRA_PRESELECT = "sharePreselect";
    /** Must match the category in app/src/main/res/xml/shortcuts.xml. */
    public static final String CATEGORY = "com.callx.app.category.SHARE_TARGET";
    public static final int MAX_TARGETS = 5;
    public static final int MAX_TEXT = 4000;

    private static final ArrayDeque<Intent> QUEUE = new ArrayDeque<>();

    private ShareDispatch() {}

    public static boolean isShare(Intent i) {
        return i != null && (i.hasExtra(EXTRA_URIS) || i.hasExtra(EXTRA_TEXT));
    }

    public static void queue(List<Intent> rest) {
        QUEUE.clear();
        QUEUE.addAll(rest);
    }

    public static void next(Activity from) {
        Intent i = QUEUE.poll();
        if (i != null) from.startActivity(i);
    }
}
