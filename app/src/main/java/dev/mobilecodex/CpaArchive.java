package dev.mobilecodex;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Separate binary-only parser. Never use the rootfs/link-permitting TarGz here. */
final class CpaArchive {
    static final long COMPRESSED_LIMIT = 32L << 20;
    static final long TAR_LIMIT = 96L << 20;
    static final long BINARY_LIMIT = 80L << 20;
    static final long DOC_LIMIT = 128L << 10;
    static final String SHA256 = "c06ba774ed0e59e41b316d2f8fa5e86d9c704c92717576685c20eb07e0683db5";
    private static final Set<String> MEMBERS = new HashSet<>(Arrays.asList(
            "cli-proxy-api", "LICENSE", "README.md", "README_CN.md", "config.example.yaml"));
    interface Cancellation { boolean cancelled(); }
    static final Cancellation NEVER = () -> false;

    private CpaArchive() {}

    static void check(Cancellation cancel) throws IOException {
        if (Thread.currentThread().isInterrupted() || cancel.cancelled()) throw new IOException("cancelled");
    }

    /** Emits solely binary bytes into caller-owned private staging; caller promotes only on return. */
    static void extract(InputStream archive, OutputStream binary, Cancellation cancel) throws IOException {
        parse(archive, binary, cancel, SHA256);
    }

    /** Synthetic-corpus hook; production ALWAYS calls extract with the immutable release pin. */
    static void parse(InputStream archive, OutputStream binary, Cancellation cancel, String expectedDigest) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (Exception impossible) { throw new IOException("digest_unavailable"); }
        Limited hashed = new Limited(new java.security.DigestInputStream(archive, digest), COMPRESSED_LIMIT, cancel);
        Gzip gzip = new Gzip(hashed, cancel);
        Limited tar = new Limited(gzip, TAR_LIMIT, cancel);
        Set<String> seen = new HashSet<>();
        byte[] header = new byte[512], buffer = new byte[8192], elf = new byte[65536];
        int elfLength = 0;
        long binarySize = 0;
        try {
            while (true) {
                exact(tar, header, 512);
                if (zero(header, 0, 512)) {
                    exact(tar, header, 512);
                    if (!zero(header, 0, 512)) throw new IOException("tar_end_marker");
                    int count;
                    while ((count = tar.read(buffer)) != -1) {
                        if (!zero(buffer, 0, count)) throw new IOException("tar_nonzero_tail");
                    }
                    if (tar.count % 512 != 0) throw new IOException("tar_truncated_tail");
                    break;
                }
                if (seen.size() >= 5) throw new IOException("tar_extra_member");
                long sum = 0;
                for (int i = 0; i < 512; i++) sum += i >= 148 && i < 156 ? 32 : header[i] & 255;
                if (octal(header, 148, 8) != sum) throw new IOException("tar_checksum");
                String name = text(header, 0, 100);
                if (!MEMBERS.contains(name) || !seen.add(name)) throw new IOException("tar_member");
                if (!zero(header, 345, 155) || !zero(header, 500, 12)) throw new IOException("tar_prefix");
                if (!(header[156] == 0 || header[156] == '0')) throw new IOException("tar_type");
                if (!zero(header, 157, 100)) throw new IOException("tar_link_name");
                // Exactly two tar signature/version forms (bytes 257..264), nothing looser:
                // POSIX ustar = "ustar\0" + "00";  GNU tar = "ustar " + " \0".
                // The pinned upstream v8.1.18 archive is GNU-format (found live on the owner's phone, 2026-12-09).
                if (!tarMagic(header)) throw new IOException("tar_signature");
                // Every numeric field is parsed, including fields we never act upon.
                octal(header, 100, 8); octal(header, 108, 8); octal(header, 116, 8);
                octal(header, 136, 12); octal(header, 329, 8); octal(header, 337, 8);
                long size = octal(header, 124, 12);
                boolean executable = name.equals("cli-proxy-api");
                if (size > (executable ? BINARY_LIMIT : DOC_LIMIT)) throw new IOException("tar_member_limit");
                if (executable && size < 64) throw new IOException("elf_short");
                if (executable) binarySize = size;
                long left = size;
                while (left > 0) {
                    check(cancel);
                    int count = (int) Math.min(buffer.length, left);
                    exact(tar, buffer, count);
                    if (executable) {
                        int capture = Math.min(count, elf.length - elfLength);
                        if (capture > 0) { System.arraycopy(buffer, 0, elf, elfLength, capture); elfLength += capture; }
                        binary.write(buffer, 0, count);
                    }
                    left -= count;
                }
                int padding = (int) ((512 - size % 512) % 512);
                exact(tar, buffer, padding);
                if (!zero(buffer, 0, padding)) throw new IOException("tar_padding");
            }
            if (!seen.equals(MEMBERS)) throw new IOException("tar_missing_member");
            validateElf(elf, elfLength, binarySize);
            check(cancel);
            if (!hex(digest.digest()).equals(expectedDigest)) throw new IOException("archive_digest");
        } finally {
            gzip.end();
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        return out.toString();
    }

    private static void validateElf(byte[] b, int captured, long size) throws IOException {
        if (captured < 64 || b[0] != 127 || b[1] != 'E' || b[2] != 'L' || b[3] != 'F'
                || b[4] != 2 || b[5] != 1 || b[6] != 1 || le(b, 18, 2) != 183
                || le(b, 20, 4) != 1 || le(b, 52, 2) != 64) throw new IOException("elf_format");
        long kind = le(b, 16, 2), offset = le(b, 32, 8), entry = le(b, 54, 2), count = le(b, 56, 2);
        if ((kind != 2 && kind != 3) || offset < 64 || entry != 56 || count < 1 || count > 128
                || offset > captured || count * entry > captured - offset || count * entry > size - offset)
            throw new IOException("elf_headers");
        for (int i = 0; i < count; i++) {
            int at = (int) (offset + i * entry);
            if (le(b, at, 4) == 3) throw new IOException("elf_interpreter");
            long fileOffset = le(b, at + 8, 8), fileSize = le(b, at + 32, 8);
            if (fileOffset > size || fileSize > size - fileOffset) throw new IOException("elf_segment");
        }
    }

    private static long le(byte[] b, int at, int width) throws IOException {
        long result = 0;
        for (int i = width - 1; i >= 0; i--) {
            if (i == 7 && (b[at + i] & 128) != 0) throw new IOException("number_overflow");
            result = (result << 8) | (b[at + i] & 255);
        }
        return result;
    }

    private static String text(byte[] b, int at, int width) throws IOException {
        int end = at;
        while (end < at + width && b[end] != 0) {
            if (b[end] < 32 || b[end] > 126) throw new IOException("tar_text");
            end++;
        }
        if (!zero(b, end, at + width - end)) throw new IOException("tar_text_tail");
        return new String(b, at, end - at, StandardCharsets.US_ASCII);
    }

    static boolean tarMagic(byte[] h) {
        boolean ustar = h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r';
        if (!ustar) return false;
        boolean posix = h[262] == 0 && h[263] == '0' && h[264] == '0';
        boolean gnu = h[262] == ' ' && h[263] == ' ' && h[264] == 0;
        return posix || gnu;
    }
    private static long octal(byte[] b, int at, int width) throws IOException {
        long result = 0;
        boolean ended = false, digit = false;
        for (int i = at; i < at + width; i++) {
            int value = b[i] & 255;
            if (value == 0 || value == ' ') { if (digit || value == 0) ended = true; continue; }
            if (ended || value < '0' || value > '7' || result > (Long.MAX_VALUE >>> 3)) throw new IOException("tar_number");
            digit = true;
            result = (result << 3) + value - '0';
        }
        return result;
    }

    private static boolean zero(byte[] b, int at, int count) {
        for (int i = at; i < at + count; i++) if (b[i] != 0) return false;
        return true;
    }

    private static void exact(InputStream in, byte[] out, int count) throws IOException {
        int offset = 0;
        while (offset < count) {
            int n = in.read(out, offset, count - offset);
            if (n <= 0) throw new IOException("archive_truncated");
            offset += n;
        }
    }

    static final class Limited extends InputStream {
        final InputStream in; final long cap; final Cancellation cancel; long count;
        Limited(InputStream in, long cap, Cancellation cancel) { this.in = in; this.cap = cap; this.cancel = cancel; }
        @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 255; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            check(cancel);
            if (len == 0) return 0;
            int allowed = (int) Math.min(len, Math.max(1, cap - count + 1));
            int n = in.read(b, off, allowed);
            if (n > 0 && (count += n) > cap) throw new IOException("archive_stream_limit");
            return n;
        }
    }

    /** One complete gzip member; verifies CRC/ISIZE and rejects concatenation/trailing garbage. */
    private static final class Gzip extends InputStream {
        final PushbackInputStream in; final Cancellation cancel;
        final Inflater inflater = new Inflater(true); final CRC32 crc = new CRC32();
        final byte[] input = new byte[8192]; int loaded; long produced; boolean done;
        Gzip(InputStream in, Cancellation cancel) throws IOException {
            this.in = new PushbackInputStream(in, 8192); this.cancel = cancel;
            try { header(); }
            catch (IOException failure) { inflater.end(); throw failure; }
        }
        private void header() throws IOException {
            CRC32 header = new CRC32();
            byte[] base = new byte[10]; exact(this.in, base, 10); header.update(base);
            int flags = base[3] & 255;
            if ((base[0] & 255) != 31 || (base[1] & 255) != 139 || base[2] != 8 || (flags & 224) != 0)
                throw new IOException("gzip_header");
            int budget = 65536;
            if ((flags & 4) != 0) {
                int a = headerByte(header), b = headerByte(header), length = a | b << 8;
                budget -= length;
                for (int i = 0; i < length; i++) headerByte(header);
            }
            for (int flag : new int[]{8, 16}) if ((flags & flag) != 0) {
                int value;
                do { if (--budget < 0) throw new IOException("gzip_header_limit"); value = headerByte(header); } while (value != 0);
            }
            if ((flags & 2) != 0) {
                int a = this.in.read(), b = this.in.read();
                if (a < 0 || b < 0 || (a | b << 8) != (header.getValue() & 65535)) throw new IOException("gzip_header_crc");
            }
        }
        int headerByte(CRC32 header) throws IOException {
            int value = in.read(); if (value < 0) throw new IOException("gzip_truncated"); header.update(value); return value;
        }
        @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 255; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (!done) {
                check(cancel);
                try {
                    int count = inflater.inflate(b, off, len);
                    if (count > 0) { crc.update(b, off, count); produced += count; return count; }
                    if (inflater.finished()) {
                        int remaining = inflater.getRemaining();
                        if (remaining > 0) in.unread(input, loaded - remaining, remaining);
                        byte[] tail = new byte[8]; exact(in, tail, 8);
                        if (le(tail, 0, 4) != crc.getValue() || le(tail, 4, 4) != (produced & 0xffffffffL))
                            throw new IOException("gzip_crc_length");
                        if (in.read() != -1) throw new IOException("gzip_trailing_member");
                        done = true;
                        return -1;
                    }
                    if (inflater.needsDictionary()) throw new IOException("gzip_dictionary");
                    if (!inflater.needsInput()) throw new IOException("gzip_stalled");
                    loaded = in.read(input);
                    if (loaded <= 0) throw new IOException("gzip_truncated");
                    inflater.setInput(input, 0, loaded);
                } catch (DataFormatException failure) { throw new IOException("gzip_deflate"); }
            }
            return -1;
        }
        void end() { inflater.end(); }
    }
}
