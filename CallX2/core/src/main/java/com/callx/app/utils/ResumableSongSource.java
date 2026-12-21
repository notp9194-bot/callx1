package com.callx.app.utils;

import java.io.IOException;

/**
 * v1496: what the adapter needs from a streaming song source (plain or E2E) to rescue a stream that broke mid-way:
 * keep the source (and its tee file) alive after the player is gone, fetch ONLY the chunks that are still missing, then
 * let the adapter play the finished cache file - instead of deleting the partial and downloading the song from byte 0.
 */
public interface ResumableSongSource {

    /**
     * Takes over the source's lifetime: the player's release()/close() no longer closes it and the partial file + bitmap
     * are kept. Returns false when this source has no tee (or is already closed) - then there is nothing to resume.
     * Main thread; never blocks on I/O.
     */
    boolean beginRecovery();

    /** Fetches only the missing chunks (big windows). Throws FatalStreamException when a resume cannot work (Range gone, tamper). */
    void completeTee() throws IOException;

    /** Ends {@link #beginRecovery}: closes the source. The partial is kept unless {@link #dropTeeCallbacks} ran first. */
    void finishRecovery();

    /** After this, close() deletes an unfinished partial instead of keeping/resuming it. */
    void dropTeeCallbacks();

    /** After this, close() KEEPS an unfinished partial + bitmap and queues no resume (the caller decides what happens next). */
    void keepPartialOnClose();

    /** v1498: % of the song's chunks already in the tee (0..100), -1 when unknown (no tee / size not known yet). Any thread. */
    int progressPercent();
}
