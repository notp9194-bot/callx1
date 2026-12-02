package com.callx.app.utils;

import androidx.annotation.Nullable;

import com.callx.app.models.Message;

/**
 * Circular video message ("video note") constants + detection.
 *
 * DESIGN (zero-schema, zero-migration): a video note is a normal
 * type="video" message, so the WHOLE existing video pipeline (local-first
 * bubble, upload queue, offline outbox, thumbnails, E2E thumb envelope,
 * Room + Firebase mapping) is reused untouched. The only difference is the
 * {@link #MARKER} stored in the already-persisted {@code Message.fileName}
 * field (unused for videos). Old app versions simply show a normal video.
 */
public final class VideoNote {

    private VideoNote() {}

    /** Stored in Message.fileName — survives Room + Firebase round trips. */
    public static final String MARKER = "callx_vnote";

    public static final long MAX_DURATION_MS = 60_000L;
    public static final long MIN_DURATION_MS = 1_000L;

    /** Circle size inside the chat list. */
    public static final float BUBBLE_DP = 200f;
    /** In-place enlarge factor while playing (1.2x-1.4x range). */
    public static final float EXPAND_SCALE = 1.3f;

    public static boolean isNote(@Nullable Message m) {
        return m != null && MARKER.equals(m.fileName) && "video".equals(m.type);
    }
}
