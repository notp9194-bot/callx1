package com.callx.app.utils;

import android.media.MediaDataSource;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.util.BitSet;

/**
 * v1493: plays a PLAIN (non-E2E) song while it downloads, through HTTP Range, and tees the very same bytes into a temp
 * file. One download serves both the player and the cache (was: MediaPlayer streamed the URL, then a second full
 * download ran next to it). A stream that stops early leaves a resumable partial (see {@link SongTee}).
 *
 * {@link #init()} MUST be called off the main thread; it throws when the server does not honour Range so the caller
 * can fall back to the classic path.
 */
@RequiresApi(23)
public final class PlainStreamingAudioSource extends MediaDataSource implements ResumableSongSource {

    static final int CHUNK = 256 * 1024;
    static final int READ_AHEAD_CHUNKS = 3;   // ~0.75 MB per request
    /** v1494: window of a BACKGROUND resume - one round trip per ~4 MB. */
    static final int RESUME_CHUNKS = 16;
    /** v1494: first request covers this many chunks (MediaPlayer asks for the 2nd right away -> one round trip less). */
    static final int INITIAL_CHUNKS = 2;
    /** v1496: adaptive read-ahead - after 2 clean windows (no reader underrun) the next window doubles, up to ~4 MB; an underrun drops it back. */
    static final int MAX_WINDOW_CHUNKS = 16;

    private final E2eStreamingAudioSource.RangeFetcher fetcher;
    private final LruCache<Integer, byte[]> chunks = new LruCache<>(24);   // 24 x 256 KB = 6 MB
    private volatile long plainSize = -1;
    private volatile int chunkCount = 0;
    private volatile boolean closed;
    private volatile boolean prefetching;
    private volatile int window = READ_AHEAD_CHUNKS;   // v1496: current prefetch window (chunks)
    private volatile int cleanStreak;
    private volatile boolean underrun;                 // set by readAt() when it had to wait for the network
    private volatile boolean recovering;               // v1496: see beginRecovery()
    private final long openedAt = android.os.SystemClock.elapsedRealtime();   // v1500
    private static final int TAIL_CHUNKS = 2;   // v1500: chunks covered by SongNet.TAIL_BYTES
    private volatile int lastReadIdx = -1;             // v1498: chunk of the previous read - a jump is a SEEK, not an underrun

    private volatile File teeFile;
    private volatile Runnable teeDone;
    private volatile BitSet teeSeed;
    private volatile E2eStreamingAudioSource.TeeResume teeIncomplete;
    private volatile SongTee tee;
    private final Object teeLock = new Object();

    public PlainStreamingAudioSource(@NonNull String url) {
        this(new E2eStreamingAudioSource.HttpRangeFetcher(url));
    }

    public PlainStreamingAudioSource(@NonNull E2eStreamingAudioSource.RangeFetcher fetcher) {
        this.fetcher = fetcher;
    }

    public synchronized void enableTee(@NonNull File tmp, @NonNull Runnable onComplete) {
        teeFile = tmp;
        teeDone = onComplete;
    }

    public synchronized void enableTee(@NonNull File tmp, @NonNull Runnable onComplete,
                                       @NonNull E2eStreamingAudioSource.TeeResume onIncomplete) {
        enableTee(tmp, onComplete);
        teeIncomplete = onIncomplete;
    }

    public synchronized void seedTee(@Nullable BitSet seen) { teeSeed = seen; }

    /** v1502: tee switched on AFTER init() (stream pre-opened on touch-down). Chunks already in memory go into the tee now. */
    public synchronized void adoptTeeLate(@NonNull File tmp, @NonNull Runnable onComplete,
                                          @NonNull E2eStreamingAudioSource.TeeResume onIncomplete) {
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

    @Nullable private byte[] readBack(int idx) {
        final SongTee t = tee;
        final byte[] c = t == null ? null : t.read(idx);
        if (c != null) return c;
        final SongTee.LocalReader lr = localReader;
        return lr == null ? null : lr.read(idx);
    }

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

    private void teeWrite(int idx, byte[] data) {
        if (teeFile == null || closed) return;
        final SongTee t = ensureTee();
        if (t != null) t.write(idx, data);
    }

    private boolean teeHas(int idx) { final SongTee t = tee; return t != null && t.has(idx); }

    public synchronized void init() throws IOException { init(false); }

    /** v1494: {@code sizeOnly} (background resume) probes with a 1-byte range - the first chunk is not needed there. */
    private void init(boolean sizeOnly) throws IOException {
        if (plainSize >= 0) return;
        final long[] total = {-1};
        final byte[] head = fetcher.fetch(0, sizeOnly ? 0 : (long) INITIAL_CHUNKS * CHUNK - 1, total);
        if (head == null || head.length == 0) throw new IOException("empty first range");
        if (total[0] <= 0) throw new E2eStreamingAudioSource.FatalStreamException("unknown resource size (no Range support)");
        plainSize = total[0];
        chunkCount = (int) ((plainSize + CHUNK - 1) / CHUNK);
        ensureTee();   // v1494: lets readAt() reuse chunks of a partial that is already on disk
        if (sizeOnly) return;
        storeChunks(head, 0);
        if (chunks.get(0) == null) { plainSize = -1; throw new IOException("first chunk missing"); }
    }

    private int expectedLen(int idx) {
        return (int) (idx < chunkCount - 1 ? CHUNK : plainSize - (long) (chunkCount - 1) * CHUNK);
    }

    /** Splits consecutive full chunks out of {@code data} (first = chunk {@code firstIdx}); a partial tail is ignored. */
    private void storeChunks(byte[] data, int firstIdx) {
        int off = 0;
        int idx = firstIdx;
        while (off < data.length && idx < chunkCount) {
            final int expect = expectedLen(idx);
            if (data.length - off < expect) break;
            final byte[] c;
            if (off == 0 && data.length == expect) c = data;   // v1494: single exact chunk - no copy
            else { c = new byte[expect]; System.arraycopy(data, off, c, 0, expect); }
            chunks.put(idx, c);
            teeWrite(idx, c);
            off += expect;
            idx++;
        }
    }

    private void load(int idx) throws IOException { load(idx, READ_AHEAD_CHUNKS); }

    private void load(int idx, int count) throws IOException {
        final int last = Math.min(chunkCount - 1, idx + count - 1);
        final long start = (long) idx * CHUNK;
        final long end = Math.min(plainSize - 1, (long) (last + 1) * CHUNK - 1);
        final byte[] data = fetcher.fetch(start, end, new long[1]);
        if (data == null) throw new IOException("empty range");
        if (closed) throw new IOException("closed");
        storeChunks(data, idx);
    }

    /** Background completion: fetches only the chunks the tee does not have yet, in big windows. Call after {@link #seedTee}/{@link #enableTee}.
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
            if (c == null) { c = readBack(idx); if (c != null) chunks.put(idx, c); }   // v1494: already on disk / in the finished cache file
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

    /** v1494: chunks from {@code from} on that are already on disk go into the memory cache (max 4); returns the first one that still needs the network. */
    private int warmFromDisk(int from) {
        int i = from;
        for (int k = 0; i < chunkCount; k++, i++) {
            if (chunks.get(i) != null) continue;
            final byte[] c = readBack(i);
            if (c == null) return i;            // first chunk that really needs the network
            if (k >= 4) return chunkCount;   // warmed enough for now; the next prefetch tick continues from disk
            chunks.put(i, c);
        }
        return i;
    }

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
        final int ahead = lastIdx + Math.max(2, window / 4);   // v1496: lead grows with the window
        if (prefetching || closed || lastIdx + 1 >= chunkCount) return;
        if (ahead < chunkCount && chunks.get(ahead) != null) return;
        int next = lastIdx + 1;
        while (next < chunkCount && chunks.get(next) != null) next++;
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
        final E2eStreamingAudioSource.TeeResume r = teeIncomplete;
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
}
