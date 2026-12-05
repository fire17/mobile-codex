package dev.mobilecodex;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Minimal streaming tar extractor: ustar, GNU longname/longlink, pax path/linkpath, symlinks, hardlinks. */
final class Tar {
    interface Progress { void onEntry(int count, String name); }

    private Tar() {}

    /** Extracts an already-decompressed tar stream. */
    static void extract(InputStream tarStream, File destDir, Progress progress) throws IOException {
        String destCanon = destDir.getCanonicalPath();
        List<String[]> pendingHardlinks = new ArrayList<>();
        byte[] header = new byte[512];
        int count = 0;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(tarStream, 65536))) {
            String longName = null, longLink = null, paxPath = null, paxLink = null;
            while (true) {
                try {
                    in.readFully(header);
                } catch (EOFException e) {
                    break;
                }
                if (isZero(header)) break;

                long size = parseNumber(header, 124, 12);
                char type = (char) header[156];
                String name = cstr(header, 0, 100);
                String link = cstr(header, 157, 100);
                if (cstr(header, 257, 5).equals("ustar")) {
                    String prefix = cstr(header, 345, 155);
                    if (!prefix.isEmpty()) name = prefix + "/" + name;
                }
                int mode = (int) parseNumber(header, 100, 8);

                if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                    byte[] data = readData(in, size);
                    if (type == 'L') longName = cstr(data, 0, data.length);
                    else if (type == 'K') longLink = cstr(data, 0, data.length);
                    else if (type == 'x') {
                        String[] kv = parsePax(data);
                        if (kv[0] != null) paxPath = kv[0];
                        if (kv[1] != null) paxLink = kv[1];
                    }
                    continue;
                }

                if (paxPath != null) name = paxPath;
                else if (longName != null) name = longName;
                if (paxLink != null) link = paxLink;
                else if (longLink != null) link = longLink;
                longName = longLink = paxPath = paxLink = null;

                File out = resolve(destDir, destCanon, name);
                if (out == null) { skip(in, size); continue; }
                count++;
                if (progress != null && (count % 200 == 0)) progress.onEntry(count, name);

                switch (type) {
                    case '5':
                        mkdirs(out);
                        chmod(out, (mode & 0777) | 0700);
                        skip(in, size);
                        break;
                    case '2':
                        mkdirs(out.getParentFile());
                        removeExisting(out);
                        try {
                            Os.symlink(link, out.getPath());
                        } catch (ErrnoException e) {
                            throw new IOException("symlink " + name + " -> " + link + ": " + e.getMessage());
                        }
                        skip(in, size);
                        break;
                    case '1':
                        pendingHardlinks.add(new String[]{name, link, Integer.toString(mode)});
                        skip(in, size);
                        break;
                    case '0':
                    case '\0':
                    case '7':
                        mkdirs(out.getParentFile());
                        removeExisting(out);
                        try (OutputStream os = new FileOutputStream(out)) {
                            copyN(in, os, size);
                        }
                        skipPadding(in, size);
                        chmod(out, (mode & 0777) | 0600);
                        break;
                    default:
                        // char/block devices, fifos etc. are not needed under proot
                        skip(in, size);
                        break;
                }
            }
        }
        for (String[] h : pendingHardlinks) {
            File out = resolve(destDir, destCanon, h[0]);
            File target = resolve(destDir, destCanon, h[1]);
            if (out == null || target == null || !target.exists()) continue;
            mkdirs(out.getParentFile());
            removeExisting(out);
            try {
                Os.link(target.getPath(), out.getPath());
                continue;
            } catch (ErrnoException ignored) {
            }
            try (InputStream is = new FileInputStream(target); OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            chmod(out, (Integer.parseInt(h[2]) & 0777) | 0600);
        }
    }

    private static File resolve(File destDir, String destCanon, String name) {
        while (name.startsWith("./")) name = name.substring(2);
        while (name.startsWith("/")) name = name.substring(1);
        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        if (name.isEmpty() || name.equals(".")) return null;
        for (String part : name.split("/")) if (part.equals("..")) return null;
        return new File(destDir, name);
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(b.length, off + len);
        while (end < max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long parseNumber(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) { // base-256
            long v = b[off] & 0x7f;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
            return v;
        }
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte c = b[i];
            if (c == 0 || c == ' ') { if (v != 0) break; else continue; }
            if (c < '0' || c > '7') break;
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    /** Returns {path, linkpath} from a pax extended header. */
    private static String[] parsePax(byte[] data) {
        String[] r = new String[2];
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int recLen;
            try {
                recLen = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recLen <= 0 || i + recLen > data.length) break;
            String rec = new String(data, sp + 1, i + recLen - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                String k = rec.substring(0, eq), v = rec.substring(eq + 1);
                if (k.equals("path")) r[0] = v;
                else if (k.equals("linkpath")) r[1] = v;
            }
            i += recLen;
        }
        return r;
    }

    private static byte[] readData(DataInputStream in, long size) throws IOException {
        if (size > 16 * 1024 * 1024) throw new IOException("tar header entry too large");
        byte[] data = new byte[(int) size];
        in.readFully(data);
        skipPadding(in, size);
        return data;
    }

    private static void copyN(DataInputStream in, OutputStream os, long size) throws IOException {
        byte[] buf = new byte[65536];
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new EOFException("truncated tar");
            os.write(buf, 0, n);
            left -= n;
        }
    }

    private static void skip(DataInputStream in, long size) throws IOException {
        long total = size + pad(size);
        byte[] buf = new byte[8192];
        while (total > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, total));
            if (n < 0) throw new EOFException("truncated tar");
            total -= n;
        }
    }

    private static void skipPadding(DataInputStream in, long size) throws IOException {
        int p = pad(size);
        if (p > 0) in.readFully(new byte[p]);
    }

    private static int pad(long size) {
        int r = (int) (size % 512);
        return r == 0 ? 0 : 512 - r;
    }

    private static void mkdirs(File dir) throws IOException {
        if (dir == null) return;
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir " + dir);
    }

    private static void chmod(File f, int mode) {
        try { Os.chmod(f.getPath(), mode); } catch (ErrnoException ignored) {}
    }

    private static void removeExisting(File f) {
        try {
            StructStat st = Os.lstat(f.getPath());
            if (OsConstants.S_ISDIR(st.st_mode)) Bootstrap.deleteRecursive(f);
            else Os.remove(f.getPath());
        } catch (ErrnoException ignored) {
        }
    }
}
