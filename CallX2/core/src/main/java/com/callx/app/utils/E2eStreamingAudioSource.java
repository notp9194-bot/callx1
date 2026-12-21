package com.callx.app.utils;

import android.media.MediaDataSource;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.BitSet;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.security.GeneralSecurityException;

/**
 * v1255 PERF: plays an E2E-encrypted song WHILE it downloads.
 *
 * Before: a tapped song was downloaded + decrypted completely (several MB) before MediaPlayer even started.
 * Now: MediaPlayer pulls decrypted bytes through {@link #readAt}; only the 64 KB GCM chunks it actually needs
 * (plus a small read-ahead window) are fetched with HTTP Range requests and decrypted on demand, so playback starts
 * after ~the first 700 KB and seeking jumps straight to the wanted chunk.
 *
 * Wire format is MediaE2ECrypto's: [magic+nonce] then chunks [len][ct+tag] (all full 64 KB plaintext except the
 * last), then [END sentinel + tag]. Every chunk is independently GCM-authenticated with its index in IV+AAD, so a
 * tampered / reordered chunk still fails. (The whole-file SHA-256 + END-marker check is skipped here, exactly like
 * the existing audio path, which never passed a digest either; the complete verified copy is cached afterwards.)
 *
 * {@link #init()} MUST be called off the main thread first: it throws IOException when the server does not honour
 * Range requests / the blob is not an encrypted stream, so the caller can fall back to the classic full download.
 */
@RequiresApi(23)
public final class E2eStreamingAudioSource extends MediaDataSource implements ResumableSongSource {

    /** Chunks fetched per HTTP request (~0.78 MB). */
    static final int READ_AHEAD_CHUNKS = 12;
    /** v1257 PERF: the very first request only needs the header + a few chunks (~0.26 MB) -> sound starts sooner;
     *  later cache misses still fetch READ_AHEAD_CHUNKS at once. */
    static final int INITIAL_CHUNKS = 4;
    /** v1496: adaptive read-ahead - after 2 clean windows (no reader underrun) the next window doubles, up to ~4 MB; an underrun drops it back. */
    static final int MAX_WINDOW_CHUNKS = 64;
    private static final int CHUNK = MediaE2ECrypto.CHUNK_SIZE;

    /** Small seam so the logic can be unit-tested without a network. */
    public interface RangeFetcher {
        /** Fetches bytes [start, endInclusive]. {@code totalOut[0]} receives the full resource size. */
        byte[] fetch(long start, long endInclusive, long[] totalOut) throws IOException;
    }

    private final byte[] key;
    private final RangeFetcher fetcher;
    private final LruCache<Integer, byte[]> chunks = new LruCache<>(96);   // v1496: 96 x 64 KB = 6 MB (a 4 MB adaptive window must fit)
    private byte[] nonce;
    private long totalCipher = -1;
    private volatile long plainSize = -1;
    private volatile int chunkCount = 0;
    private volatile boolean closed;
    private volatile boolean prefetching;
    private volatile int window = READ_AHEAD_CHUNKS;   // v1496: current prefetch window (chunks)
    private volatile int cleanStreak;
    private volatile boolean underrun;                 // set by readAt() when it had to wait for the network
    private volatile boolean recovering;               // v1496: see beginRecovery()
    private final long openedAt = android.os.SystemClock.elapsedRealtime();   // v1500
    private static final int TAIL_CHUNKS = 6;   // v1500: chunks covered by SongNet.TAIL_BYTES
    private volatile int lastReadIdx = -1;             // v1498: chunk of the previous read - a jump is a SEEK, not an underrun

    // v1257 PERF: "tee" - every decrypted chunk is also written (positionally) into a temp file. v1493: via SongTee; a stream
    // that stops early KEEPS its partial file + chunk bitmap (TeeResume) so only the missing chunks are fetched later.
    /** Called from {@link #close()} when the stream stopped before every chunk was seen; the temp file is kept. */
    public interface TeeResume { void onIncomplete(@NonNull File tmp, @NonNull BitSet seen); }

    /** v1494: thrown for errors a retry or a resume cannot fix (tampered chunk, not an encrypted stream, Range ignored). */
    public static class FatalStreamException extends IOException {
        public FatalStreamException(String m) { super(m); }
        public FatalStreamException(String m, Throwable c) { super(m, c); }
    }

    /** v1494: window of a BACKGROUND resume - one round trip per ~4 MB instead of per ~0.78 MB. */
    static final int RESUME_CHUNKS = 64;

    private volatile File teeFile;
    private volatile Runnable teeDone;
    private volatile BitSet teeSeed;
    private volatile TeeResume teeIncomplete;
    private volatile SongTee tee;
    private final Object teeLock = new Object();

    /** Call before {@link #init()}. {@code onComplete} runs (once, on the tee writer thread) with the temp file fully written. */
    public synchronized void enableTee(@NonNull File tmp, @NonNull Runnable onComplete) {
        teeFile = tmp;
        teeDone = onComplete;
    }

    public synchronized void enableTee(@NonNull File tmp, @NonNull Runnable onComplete, @NonNull TeeResume onIncomplete) {
        enableTee(tmp, onComplete);
        teeIncomplete = onIncomplete;
    }

    /** Resume: chunks already present in {@code tmp} (trusted only while the file still has its final size). */
    public synchronized void seedTee(@Nullable BitSet seen) { teeSeed = seen; }

    /** v1502: tee switched on AFTER init() (a stream that was pre-opened on touch-down, before the user committed with a tap).
     *  The first chunks already sit in memory, so they are written into the tee now - no re-fetch of them later. */
    public synchronized void adoptTeeLate(@NonNull File tmp, @NonNull Runnable onComplete, @NonNull TeeResume onIncomplete) {
        enableTee(tmp, onComplete, onIncomplete);
        if (ensureTee() == null) return;
        for (int i = 0; i < chunkCount && i < 16; i++) {
            final byte[] c = chunks.get(i);
            if (c != null) teeWrite(i, c);
        }
    }

    @Override public synchronized void dropTeeCallbacks() { teeIncomplete = null; }

    /** v1494: receives the finished cache file once the tee was adopted. */
    public interface LocalFileSink { void onLocal(@NonNull File f); }

    private volatile SongTee.LocalReader localReader;

    /** v1494: the song is now fully in the cache - seeks / replays of chunks no longer in memory read it instead of the network.
     *  v1496: through ONE open handle (was: open + close per chunk). */
    public void setLocalFile(@Nullable File f) {
        final SongTee.LocalReader old = localReader;
        if (f == null || plainSize < 0 || chunkCount <= 0 || closed) {
            localReader = null;
            if (old != null) old.close();
            return;
        }
        final SongTee.LocalReader nr = new SongTee.LocalReader(f, CHUNK, chunkCount, plainSize);
        localReader = nr;
        if (old != null) old.close();
        if (closed) { localReader = null; nr.close(); }   // closed while we were creating it
    }

    // ── v1496: recovery of a stream that broke mid-way (see ResumableSongSource) ────────────────────────────────
    @Override public synchronized boolean beginRecovery() {
        if (closed || teeFile == null) return false;
        recovering = true;
        teeIncomplete = (f, seen) -> { };   // keep the partial + bitmap, queue no parallel resume
        chunks.evictAll();                  // the player is gone - give the memory back
        return true;
    }

    @Override public void finishRecovery() { recovering = false; close(); }

    @Override public synchronized void keepPartialOnClose() { teeIncomplete = (f, seen) -> { }; }

    public boolean isClosed() { return closed; }

    /** v1494: no lock on the source - creating the tee is a one-time, tiny critical section; writes only enqueue. */
    @Nullable private SongTee ensureTee() {
        SongTee t = tee;
        if (t != null) return t;
        final File f = teeFile;
        if (f == null || closed) return null;
        synchronized (teeLock) {
            if (tee == null) {
                if (plainSize < 0 || chunkCount <= 0) return null;
                tee = new SongTee(f, plainSize, CHUNK, chunkCount, teeSeed, teeDone);
            }
            return tee;
        }
    }

    private void teeWrite(int idx, byte[] plain) {
        if (teeFile == null || closed) return;
        final SongTee t = ensureTee();
        if (t != null) t.write(idx, plain);
    }

    private boolean teeHas(int idx) { final SongTee t = tee; return t != null && t.has(idx); }

    /** Background completion: fetches only the chunks the tee does not have yet, in big windows.
     *  v1498: two windows at a time (two parallel Range requests) - much faster on Wi-Fi. */
    @Override public void completeTee() throws IOException {
        synchronized (this) { init(true); }
        ensureTee();
        int i = 0;
        while (i < chunkCount && !closed) {
            while (i < chunkCount && teeHas(i)) i++;
            if (i >= chunkCount) break;
            final int a = i;
            final int na = missingRun(a);
            int j = a + na;
            while (j < chunkCount && teeHas(j)) j++;
            if (j < chunkCount) {
                final int b = j;
                final int nb = missingRun(b);
                SongExecutor.runPair(() -> load(a, na), () -> load(b, nb));
                if (!teeHas(b)) throw new IOException("chunk " + b + " not delivered");
            } else {
                load(a, na);
            }
            if (!teeHas(a)) throw new IOException("chunk " + a + " not delivered");
        }
    }

    /** Length (max RESUME_CHUNKS) of the run of missing chunks that starts at {@code i}. */
    private int missingRun(int i) {
        int n = 1;
        while (n < RESUME_CHUNKS && i + n < chunkCount && !teeHas(i + n)) n++;
        return n;
    }

    /** v1498: % of chunks already in the tee; -1 when unknown. */
    @Override public int progressPercent() {
        final SongTee t = tee;
        final int n = chunkCount;
        if (t == null || n <= 0) return -1;
        return Math.min(100, (int) (t.queuedCount() * 100L / n));
    }

    public E2eStreamingAudioSource(@NonNull final String url, @NonNull byte[] key) {
        this(new HttpRangeFetcher(url), key);
    }

    public E2eStreamingAudioSource(@NonNull RangeFetcher fetcher, @NonNull byte[] key) {
        this.fetcher = fetcher;
        this.key = key;
    }

    /** First request: header + the first chunks. Throws if streaming is not possible. */
    public synchronized void init() throws IOException { init(false); }

    /** v1494: {@code headerOnly} (background resume) fetches just the stream header - no chunk is needed up front. */
    private void init(boolean headerOnly) throws IOException {
        if (plainSize >= 0) return;
        final long[] total = {-1};
        final long want = MediaE2ECrypto.STREAM_HEADER_LEN + (headerOnly ? 0L : (long) INITIAL_CHUNKS * MediaE2ECrypto.FULL_FRAME_LEN);
        final byte[] head = fetcher.fetch(0, want - 1, total);
        if (head == null || head.length < MediaE2ECrypto.STREAM_HEADER_LEN || !MediaE2ECrypto.hasMagic(head)) {
            throw new FatalStreamException("not an encrypted-media stream");
        }
        if (total[0] <= 0) throw new FatalStreamException("unknown resource size (no Range support)");
        totalCipher = total[0];
        nonce = MediaE2ECrypto.nonceOf(head);
        final long dataBytes = totalCipher - MediaE2ECrypto.STREAM_HEADER_LEN - MediaE2ECrypto.END_MARKER_LEN;
        if (dataBytes < 0) throw new FatalStreamException("implausible size " + totalCipher);
        final long full = dataBytes / MediaE2ECrypto.FULL_FRAME_LEN;
        final long rem = dataBytes % MediaE2ECrypto.FULL_FRAME_LEN;
        if (rem != 0 && rem <= MediaE2ECrypto.FRAME_OVERHEAD) throw new FatalStreamException("implausible tail " + rem);
        plainSize = full * CHUNK + (rem == 0 ? 0 : rem - MediaE2ECrypto.FRAME_OVERHEAD);
        chunkCount = (int) (full + (rem == 0 ? 0 : 1));
        ensureTee();   // v1494: lets readAt() reuse chunks of a partial that is already on disk
        if (headerOnly) return;
        decodeFrames(head, MediaE2ECrypto.STREAM_HEADER_LEN, 0);
        if (plainSize > 0 && chunks.get(0) == null) throw new IOException("first chunk missing");
    }

    @Override public synchronized long getSize() throws IOException {
        if (plainSize < 0) init();
        return plainSize;
    }

    @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) throw new IOException("closed");
        if (plainSize < 0) init();
        if (position < 0 || position >= plainSize) return -1;
        if (size <= 0) return 0;
        int done = 0;
        long pos = position;
        int lastIdx = -1;
        int prev = lastReadIdx;
        while (done < size && pos < plainSize) {
            final int idx = (int) (pos / CHUNK);
            lastIdx = idx;
            final boolean seek = prev >= 0 && (idx < prev || idx > prev + 1);   // v1498
            prev = idx;
            byte[] c = chunks.get(idx);
            if (c == null) { c = readBack(idx); if (c != null) chunks.put(idx, c); }   // v1494: already on disk
            if (c == null) { if (!seek) noteUnderrun(); else if (idx >= chunkCount - TAIL_CHUNKS && android.os.SystemClock.elapsedRealtime() - openedAt < 3_000L) SongNet.noteTailRead(); load(idx); c = chunks.get(idx); }   // v1496: the reader waited for the network; v1498: a seek keeps the grown window
            if (c == null) throw new IOException("chunk " + idx + " unavailable");
            final int inChunk = (int) (pos - (long) idx * CHUNK);
            final int n = Math.min(size - done, c.length - inChunk);
            if (n <= 0) break;
            System.arraycopy(c, inChunk, buffer, offset + done, n);
            done += n;
            pos += n;
        }
        if (lastIdx >= 0) { lastReadIdx = lastIdx; maybePrefetch(lastIdx); }
        return done == 0 ? -1 : done;
    }

    @Nullable private byte[] readBack(int idx) {
        final SongTee t = tee;
        final byte[] c = t == null ? null : t.read(idx);
        if (c != null) return c;
        final SongTee.LocalReader lr = localReader;
        return lr == null ? null : lr.read(idx);
    }

    /** v1494: chunks from {@code from} on that are already on disk go into the memory cache (max 8); returns the first one that still needs the network. */
    private int warmFromDisk(int from) {
        int i = from;
        for (int k = 0; i < chunkCount; k++, i++) {
            if (chunks.get(i) != null) continue;
            final byte[] c = readBack(i);
            if (c == null) return i;            // first chunk that really needs the network
            if (k >= 8) return chunkCount;   // warmed enough for now; the next prefetch tick continues from disk
            chunks.put(i, c);
        }
        return i;
    }

    /** v1257 PERF: when fewer than 4 decoded chunks lie ahead of the reader, fetch the next window on a background
     *  thread (network I/O runs WITHOUT holding any lock, so cached reads never wait behind it). */
    private void noteUnderrun() { underrun = true; window = READ_AHEAD_CHUNKS; cleanStreak = 0; }

    /** v1496: prefetch with the current window; two windows in a row without an underrun double it (max 4 MB). */
    private void prefetchLoad(int from) throws IOException {
        final int w = window;
        underrun = false;
        load(from, w);
        if (!underrun && !closed && ++cleanStreak >= 2 && w < MAX_WINDOW_CHUNKS) {
            window = Math.min(MAX_WINDOW_CHUNKS, w * 2);
            cleanStreak = 0;
        }
    }

    private void maybePrefetch(final int lastIdx) {
        final int ahead = lastIdx + Math.max(4, window / 4);   // v1496: lead grows with the window
        if (prefetching || closed || lastIdx + 1 >= chunkCount) return;
        if (ahead < chunkCount && chunks.get(ahead) != null) return;
        int next = lastIdx + 1;
        while (next < chunkCount && chunks.get(next) != null) next++;   // first missing chunk after the reader
        if (next >= chunkCount) return;
        final int from = next;
        prefetching = true;
        SongExecutor.execute(() -> {   // v1498: dedicated song pool, not the shared 4-thread one
            try { if (!closed) { final int f = warmFromDisk(from); if (f < chunkCount) prefetchLoad(f); } }
            catch (Exception ignored) { /* the reader retries on its own miss and reports the real error */ }
            finally { prefetching = false; }
        });
    }

    @Override public synchronized void close() {
        if (recovering) return;   // v1496: recovery owns the lifetime - finishRecovery() closes for real
        closed = true;
        chunks.evictAll();
        final SongTee.LocalReader lr = localReader;
        localReader = null;
        if (lr != null) lr.close();
        final File f = teeFile;
        if (f == null) return;
        final SongTee t = tee;
        if (t != null && t.isFinished()) return;   // complete, or dropped after a write error
        final TeeResume r = teeIncomplete;
        teeIncomplete = null;
        if (t == null) {
            if (r != null) { try { r.onIncomplete(f, new BitSet()); } catch (Throwable ignored) { } }
            else f.delete();
            return;
        }
        // v1494: async - waits (on the writer thread, not here) for queued writes, keeps file + bitmap
        t.suspendAsync(seen -> {
            if (r != null) { try { r.onIncomplete(f, seen); } catch (Throwable ignored) { } }
            else { f.delete(); SongTee.mapFileFor(f).delete(); }
        });
    }

    /** Fetch + decrypt chunk {@code idx} and the next READ_AHEAD_CHUNKS-1 chunks in one Range request (no lock held on the network call). */
    private void load(int idx) throws IOException { load(idx, READ_AHEAD_CHUNKS); }

    private void load(int idx, int count) throws IOException {
        final long start = MediaE2ECrypto.STREAM_HEADER_LEN + (long) idx * MediaE2ECrypto.FULL_FRAME_LEN;
        final int last = Math.min(chunkCount - 1, idx + count - 1);
        long end = MediaE2ECrypto.STREAM_HEADER_LEN + (long) (last + 1) * MediaE2ECrypto.FULL_FRAME_LEN - 1;
        end = Math.min(end, totalCipher - 1);
        final byte[] data = fetcher.fetch(start, end, new long[1]);
        if (data == null) throw new IOException("empty range");
        if (closed) throw new IOException("closed");
        decodeFrames(data, 0, idx);
    }

    /** Decodes consecutive frames starting at {@code off} (first frame = chunk {@code firstIdx}); a partial tail is ignored. */
    private void decodeFrames(byte[] data, int off, int firstIdx) throws IOException {
        int idx = firstIdx;
        int p = off;
        while (p + 4 <= data.length) {
            final int len = ((data[p] & 0xFF) << 24) | ((data[p + 1] & 0xFF) << 16)
                    | ((data[p + 2] & 0xFF) << 8) | (data[p + 3] & 0xFF);
            if (len == MediaE2ECrypto.END_SENTINEL) break;
            if (len < MediaE2ECrypto.FRAME_OVERHEAD - 4 || len > CHUNK + (MediaE2ECrypto.FRAME_OVERHEAD - 4)) {
                throw new FatalStreamException("implausible chunk length " + len);
            }
            if (p + 4 + len > data.length) break;
            try {
                final byte[] plain = MediaE2ECrypto.decryptChunk(key, nonce, idx, data, p + 4, len);   // v1502: no ciphertext copy, cached Cipher
                chunks.put(idx, plain);
                if (teeFile != null) teeWrite(idx, plain);
            } catch (GeneralSecurityException e) {
                throw new FatalStreamException("chunk " + idx + " failed authentication", e);
            }
            idx++;
            p += 4 + len;
        }
    }

    /** HTTP Range fetcher. A server that ignores Range (200 instead of 206) is an error -> caller falls back.
     *  v1494: transient failures (timeout, reset, 5xx) are retried twice (200 ms, 600 ms) before giving up. */
    static final class HttpRangeFetcher implements RangeFetcher {
        private static final long[] BACKOFF_MS = {200L, 600L};
        private final String url;
        HttpRangeFetcher(String url) { this.url = url; }

        @Override public byte[] fetch(long start, long endInclusive, long[] totalOut) throws IOException {
            IOException last = null;
            for (int attempt = 0; attempt <= BACKOFF_MS.length; attempt++) {
                try {
                    return fetchOnce(start, endInclusive, totalOut);
                } catch (FatalStreamException e) {
                    throw e;   // Range ignored / client error: retrying cannot help
                } catch (IOException e) {
                    last = e;
                    if (attempt == BACKOFF_MS.length) break;
                    try { Thread.sleep(BACKOFF_MS[attempt]); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
                }
            }
            throw last;
        }

        /** v1498 PERF: shared pooled OkHttp client (HTTP/2, reuses the connection pre-opened on touch-down) - see SongNet. */
        private byte[] fetchOnce(long start, long endInclusive, long[] totalOut) throws IOException {
            return SongNet.fetchRange(url, start, endInclusive, totalOut);
        }
    }
}
