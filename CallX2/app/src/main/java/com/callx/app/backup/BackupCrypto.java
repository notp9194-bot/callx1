package com.callx.app.backup;

import java.io.*;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** File = "CXB2" | salt(16) | chunks of [length | iv | AES-256-GCM]. Plain stream = gzip of JSON lines. */
final class BackupCrypto {
    private static final byte[] MAGIC = {'C', 'X', 'B', '2'};
    private static final int ITERATIONS = 210_000;

    static byte[] newSalt() { byte[] s = new byte[16]; new SecureRandom().nextBytes(s); return s; }

    static byte[] saltOf(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            byte[] head = new byte[20];
            in.readFully(head);
            if (!Arrays.equals(Arrays.copyOf(head, 4), MAGIC)) throw new IOException("Backup file sahi nahi hai");
            return Arrays.copyOfRange(head, 4, 20);
        }
    }

    /** PBKDF2-HMAC-SHA256, one 32-byte block (works on API 23 too). */
    static byte[] deriveKey(String password, byte[] salt) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(password.getBytes("UTF-8"), "HmacSHA256"));
        mac.update(salt);
        byte[] u = mac.doFinal(new byte[]{0, 0, 0, 1});
        byte[] out = u.clone();
        for (int i = 1; i < ITERATIONS; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return out;
    }

    private static final int CHUNK = 64 * 1024;

    private static Cipher cipher(int mode, byte[] key, byte[] iv, int index, boolean last) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        // Binds order and end of file: a reordered or cut-off backup fails to decrypt.
        c.updateAAD(new byte[]{(byte) (index >>> 24), (byte) (index >>> 16), (byte) (index >>> 8),
                (byte) index, (byte) (last ? 1 : 0)});
        return c;
    }

    static OutputStream encryptTo(File file, byte[] key, byte[] salt) throws Exception {
        return encryptTo(file, key, salt, java.util.zip.Deflater.DEFAULT_COMPRESSION);
    }

    /** level NO_COMPRESSION for photos / video / audio: same format, without wasting CPU on them. */
    static OutputStream encryptTo(File file, byte[] key, byte[] salt, int level) throws Exception {
        final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)));
        out.write(MAGIC);
        out.write(salt);
        GZIPOutputStream zip = new GZIPOutputStream(new OutputStream() {
            private final byte[] buf = new byte[CHUNK];
            private final SecureRandom random = new SecureRandom();
            private int used, index;
            private boolean closed;

            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                while (len > 0) {
                    if (used == CHUNK) flushChunk(false);
                    int n = Math.min(len, CHUNK - used);
                    System.arraycopy(b, off, buf, used, n);
                    used += n; off += n; len -= n;
                }
            }

            private void flushChunk(boolean last) throws IOException {
                try {
                    byte[] iv = new byte[12];
                    random.nextBytes(iv);
                    byte[] sealed = cipher(Cipher.ENCRYPT_MODE, key, iv, index++, last).doFinal(buf, 0, used);
                    out.writeBoolean(last);
                    out.writeInt(sealed.length);
                    out.write(iv);
                    out.write(sealed);
                    used = 0;
                } catch (Exception e) { throw new IOException(e); }
            }

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try { flushChunk(true); } finally { out.close(); }
            }
        }, CHUNK) {{ def.setLevel(level); }};
        return zip;
    }

    /** Reading throws an IOException caused by AEADBadTagException when the password is wrong. */
    static InputStream decryptFrom(File file, byte[] key) throws IOException {
        final DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)));
        in.readFully(new byte[20]);
        return new GZIPInputStream(new InputStream() {
            private byte[] plain = new byte[0];
            private int pos, index;
            private boolean last;

            private boolean fill() throws IOException {
                while (pos == plain.length) {
                    if (last) return false;
                    last = in.readBoolean();
                    int length = in.readInt();
                    if (length < 16 || length > CHUNK + 16) throw new IOException("Backup file kharab hai");
                    byte[] iv = new byte[12], sealed = new byte[length];
                    in.readFully(iv);
                    in.readFully(sealed);
                    try {
                        plain = cipher(Cipher.DECRYPT_MODE, key, iv, index++, last).doFinal(sealed);
                    } catch (Exception e) { throw new IOException(e); }
                    pos = 0;
                }
                return true;
            }

            @Override public int read() throws IOException { return fill() ? plain[pos++] & 0xff : -1; }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                if (!fill()) return -1;
                int n = Math.min(len, plain.length - pos);
                System.arraycopy(plain, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override public void close() throws IOException { in.close(); }
        });
    }
}
