package com.callx.app.utils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.BitSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * v1493/v1494: writes the chunks of a song that is being streamed into a temp file (positionally) and remembers which
 * chunks it has. When every chunk is in, {@code onComplete} runs. If the stream stops early the file is KEPT
 * ({@link #suspendAsync}) together with its chunk bitmap, so a later pass only has to fetch the missing chunks.
 *
 * v1494 PERF:
 *  - disk writes run on ONE shared low-priority writer thread; the decoder / network thread only enqueues the (already
 *    in-memory, never mutated again) chunk array, so it never waits for the disk (was: 64-256 KB write inside a lock).
 *  - the chunk bitmap is mirrored to a tiny sidecar file (every few chunks + on suspend), so a partial survives an app
 *    kill and the next play seeds itself from it.
 *  - chunks that were already written can be read back from the temp file ({@link #read}), so a replay of a partly
 *    downloaded song does not re-download what is on disk.
 */
final class SongTee {

    interface BitmapSink { void accept(@NonNull BitSet written); }

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(() -> {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
            r.run();
        }, "song-tee-writer");
        t.setDaemon(true);
        return t;
    });

    /** Back-pressure: a decoder that is this far ahead of the disk waits instead of piling up memory. */
    private static final long MAX_PENDING_BYTES = 8L * 1024 * 1024;
    private static final int PERSIST_EVERY = 8;
    private static final int MAP_MAGIC = 0x53544D31;   // "STM1"

    private final File file;
    private final File mapFile;
    private final long plainSize;
    private final int chunkSize;
    private final int chunkCount;
    private final Runnable onComplete;

    // guarded by `this`
    private final BitSet queued = new BitSet();    // accepted for writing (or already on disk)
    private final BitSet written = new BitSet();   // really on disk
    private long pendingBytes;
    private boolean stopping;                      // no new writes accepted
    private boolean finished;                      // complete / suspended / aborted - file is no longer ours to read

    // writer-thread only
    private RandomAccessFile raf;
    private int sincePersist;

    // v1496: ONE read handle for every read() (was: open + close per chunk). Guarded by readLock; closed with the tee.
    private final Object readLock = new Object();
    private RandomAccessFile reader;
    private boolean readerClosed;

    SongTee(@NonNull File file, long plainSize, int chunkSize, int chunkCount,
            @Nullable BitSet seed, @Nullable Runnable onComplete) {
        this.file = file;
        this.mapFile = mapFileFor(file);
        this.plainSize = plainSize;
        this.chunkSize = chunkSize;
        this.chunkCount = chunkCount;
        this.onComplete = onComplete;
        // a seed (explicit, or the sidecar map) is only trusted while its temp file is still there with the exact final size
        if (file.exists() && file.length() == plainSize) {
            BitSet s = (seed != null && !seed.isEmpty()) ? seed : readMap(mapFile, plainSize, chunkSize);
            if (s != null && !s.isEmpty()) { queued.or(s); written.or(s); }
        }
    }

    static File mapFileFor(@NonNull File tmp) {
        final String p = tmp.getPath();
        return new File(p.endsWith(".tmp") ? p.substring(0, p.length() - 4) + ".map" : p + ".map");
    }

    /** True when chunk {@code idx} is accepted (queued or on disk) - the caller need not fetch it again. */
    synchronized boolean has(int idx) { return queued.get(idx); }

    /** v1498: chunks accepted so far (for the recovery % shown in the bubble). */
    synchronized int queuedCount() { return queued.cardinality(); }

    synchronized boolean isFinished() { return finished; }

    /** Non-blocking for the disk: queues {@code data} (the array must not be modified afterwards). */
    void write(int idx, @NonNull byte[] data) {
        synchronized (this) {
            if (stopping || finished || queued.get(idx)) return;
            try {
                while (pendingBytes > MAX_PENDING_BYTES && !stopping) wait(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (stopping || finished || queued.get(idx)) return;
            queued.set(idx);
            pendingBytes += data.length;
        }
        try {
            WRITER.execute(() -> doWrite(idx, data));
        } catch (RejectedExecutionException e) {
            synchronized (this) { queued.clear(idx); pendingBytes -= data.length; notifyAll(); }
        }
    }

    /** Reads a chunk that is already on disk (null when it is not, or the file is gone). Safe from any thread. */
    @Nullable byte[] read(int idx) {
        synchronized (this) {
            if (finished || !written.get(idx)) return null;
        }
        synchronized (readLock) {
            if (readerClosed) return null;
            synchronized (this) { if (finished) return null; }   // closed meanwhile: never reopen a handle that nobody would close
            try {
                if (reader == null) {
                    final RandomAccessFile r = new RandomAccessFile(file, "r");
                    if (r.length() != plainSize) { try { r.close(); } catch (IOException ignored) { } return null; }
                    reader = r;
                }
                return readFrom(reader, idx, chunkSize, chunkCount, plainSize);
            } catch (IOException e) {
                closeReaderLocked();
                return null;
            }
        }
    }

    private void closeReader() {
        synchronized (readLock) { readerClosed = true; closeReaderLocked(); }
    }

    private void closeReaderLocked() {
        try { if (reader != null) reader.close(); } catch (IOException ignored) { }
        reader = null;
    }

    static int chunkLen(int idx, int chunkSize, int chunkCount, long plainSize) {
        return (int) (idx < chunkCount - 1 ? chunkSize : plainSize - (long) (chunkCount - 1) * chunkSize);
    }

    @Nullable private static byte[] readFrom(@NonNull RandomAccessFile r, int idx, int chunkSize, int chunkCount, long plainSize) throws IOException {
        if (idx < 0 || idx >= chunkCount) return null;
        final int len = chunkLen(idx, chunkSize, chunkCount, plainSize);
        if (len <= 0) return null;
        r.seek((long) idx * chunkSize);
        final byte[] b = new byte[len];
        r.readFully(b);
        return b;
    }

    /** v1494: reads chunk {@code idx} of a complete or partial plaintext file (null when missing / unreadable). Opens the file per call - prefer {@link LocalReader}. */
    @Nullable static byte[] readChunk(@NonNull File f, int idx, int chunkSize, int chunkCount, long plainSize) {
        if (idx < 0 || idx >= chunkCount) return null;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            if (r.length() != plainSize) return null;
            return readFrom(r, idx, chunkSize, chunkCount, plainSize);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * v1496: one open handle over a COMPLETE plaintext file (the finished cache file). A seek back / a prefetch warm-up
     * reads many chunks - they all share this handle instead of paying open()+close() each. Thread safe.
     */
    static final class LocalReader {
        private final File f;
        private final int chunkSize;
        private final int chunkCount;
        private final long plainSize;
        private RandomAccessFile raf;
        private boolean closed;
        private boolean bad;

        LocalReader(@NonNull File f, int chunkSize, int chunkCount, long plainSize) {
            this.f = f; this.chunkSize = chunkSize; this.chunkCount = chunkCount; this.plainSize = plainSize;
        }

        @Nullable synchronized byte[] read(int idx) {
            if (closed || bad) return null;
            try {
                if (raf == null) {
                    raf = new RandomAccessFile(f, "r");
                    if (raf.length() != plainSize) { bad = true; closeRaf(); return null; }
                }
                return readFrom(raf, idx, chunkSize, chunkCount, plainSize);
            } catch (IOException e) {
                bad = true;
                closeRaf();
                return null;
            }
        }

        synchronized void close() { closed = true; closeRaf(); }

        private void closeRaf() {
            try { if (raf != null) raf.close(); } catch (IOException ignored) { }
            raf = null;
        }
    }

    private void doWrite(int idx, byte[] data) {
        boolean complete = false;
        boolean persist = false;
        try {
            synchronized (this) { if (finished) return; }
            if (raf == null) {
                raf = new RandomAccessFile(file, "rw");
                if (raf.length() != plainSize) {
                    synchronized (this) {
                        if (!written.isEmpty()) throw new IOException("tmp changed under us");
                    }
                    raf.setLength(plainSize);
                }
            }
            raf.seek((long) idx * chunkSize);
            raf.write(data, 0, data.length);
            synchronized (this) {
                written.set(idx);
                complete = written.cardinality() == chunkCount;
                if (complete) finished = true;
            }
            if (complete) {
                closeQuietly();
                closeReader();   // v1496: before onComplete renames the file
                mapFile.delete();
                if (onComplete != null) { try { onComplete.run(); } catch (Throwable ignored) { } }
            } else if (++sincePersist >= PERSIST_EVERY) {
                sincePersist = 0;
                persist = true;
            }
            if (persist) persistMap();
        } catch (IOException e) {
            failOnWriter();
        } finally {
            synchronized (this) { pendingBytes -= data.length; notifyAll(); }
        }
    }

    /**
     * Stops accepting writes; once every already-queued write is on disk, closes the file, saves the bitmap and hands a
     * copy of it to {@code sink} (skipped when the song completed in the meantime). The file is KEPT. Never blocks.
     */
    void suspendAsync(@NonNull BitmapSink sink) {
        synchronized (this) { stopping = true; notifyAll(); }
        try {
            WRITER.execute(() -> {
                final BitSet copy;
                synchronized (this) {
                    if (finished) return;   // completed (renamed into the cache) or failed + deleted
                    finished = true;
                    copy = (BitSet) written.clone();
                }
                closeQuietly();
                closeReader();
                persistMap();
                try { sink.accept(copy); } catch (Throwable ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    /** Stops writing and deletes the temp file + bitmap (after every queued write has been flushed). */
    void abort() {
        synchronized (this) { stopping = true; notifyAll(); }
        try { WRITER.execute(this::failOnWriter); } catch (RejectedExecutionException ignored) { }
    }

    private void failOnWriter() {
        synchronized (this) { stopping = true; finished = true; notifyAll(); }
        closeQuietly();
        closeReader();
        file.delete();
        mapFile.delete();
    }

    private void closeQuietly() {
        try { if (raf != null) raf.close(); } catch (IOException ignored) { }
        raf = null;
    }

    // ── sidecar bitmap ────────────────────────────────────────────────────────────────────────────────────────────
    private void persistMap() {
        final BitSet copy;
        synchronized (this) { copy = (BitSet) written.clone(); }
        if (copy.isEmpty()) return;
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(mapFile))) {
            final byte[] bits = copy.toByteArray();
            out.writeInt(MAP_MAGIC);
            out.writeLong(plainSize);
            out.writeInt(chunkSize);
            out.writeInt(bits.length);
            out.write(bits);
        } catch (IOException ignored) { }
    }

    @Nullable
    private static BitSet readMap(@NonNull File mapFile, long plainSize, int chunkSize) {
        if (!mapFile.exists()) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(mapFile))) {
            if (in.readInt() != MAP_MAGIC) return null;
            if (in.readLong() != plainSize || in.readInt() != chunkSize) return null;
            final int n = in.readInt();
            if (n < 0 || n > 1_000_000) return null;
            final byte[] bits = new byte[n];
            in.readFully(bits);
            return BitSet.valueOf(bits);
        } catch (IOException e) {
            return null;   // torn / unreadable -> ignore, the song is simply re-fetched
        }
    }
}
