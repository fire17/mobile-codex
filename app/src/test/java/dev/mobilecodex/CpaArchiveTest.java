package dev.mobilecodex;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import static org.junit.Assert.*;

/** Synthetic parser corpus only, NOT the pinned release or Android execution. */
public class CpaArchiveTest {
    private static final String[] NAMES = {"cli-proxy-api", "LICENSE", "README.md", "README_CN.md", "config.example.yaml"};
    private static byte[] elf() {
        byte[] b = new byte[128];
        b[0] = 127; b[1] = 'E'; b[2] = 'L'; b[3] = 'F'; b[4] = 2; b[5] = 1; b[6] = 1;
        b[16] = 2; b[18] = (byte) 183; b[20] = 1; b[32] = 64; b[52] = 64; b[54] = 56; b[56] = 1;
        b[64] = 1; b[96] = (byte) 128;
        return b;
    }
    private static void put(byte[] h, int at, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII); System.arraycopy(b, 0, h, at, b.length);
    }
    private static void number(byte[] h, int at, int width, long n) {
        Arrays.fill(h, at, at + width, (byte) '0');
        String s = Long.toOctalString(n); put(h, at + width - 1 - s.length(), s); h[at + width - 1] = 0;
    }
    private static void checksum(byte[] h) {
        Arrays.fill(h, 148, 156, (byte) ' '); long sum = 0; for (byte b : h) sum += b & 255;
        number(h, 148, 7, sum); h[155] = ' ';
    }
    private static byte[] header(String name, long size, char type) {
        byte[] h = new byte[512]; put(h, 0, name); number(h, 100, 8, 0700);
        number(h, 108, 8, 0); number(h, 116, 8, 0); number(h, 124, 12, size); number(h, 136, 12, 0);
        h[156] = (byte) type; put(h, 257, "ustar"); put(h, 263, "00"); checksum(h); return h;
    }
    private static byte[] gzip(byte[] tar) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) { out.write(tar); }
        return bytes.toByteArray();
    }
    private static byte[] tar(String[] names, char type, byte[] executable) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < names.length; i++) {
            byte[] body = i == 0 ? executable : new byte[]{'s'};
            out.write(header(names[i], body.length, i == 0 ? type : '0')); out.write(body);
            out.write(new byte[(512 - body.length % 512) % 512]);
        }
        out.write(new byte[1024]); return out.toByteArray();
    }
    private static byte[] validTar() throws Exception { return tar(NAMES, '0', elf()); }
    private static String digest(byte[] bytes) throws Exception { return CpaArchive.hex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static byte[] parse(byte[] gzip) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CpaArchive.parse(new ByteArrayInputStream(gzip), out, CpaArchive.NEVER, digest(gzip)); return out.toByteArray();
    }
    private static void rejects(byte[] gzip) throws Exception {
        try { parse(gzip); fail("malicious fixture accepted"); }
        catch (IOException expected) { assertNotNull(expected.getMessage()); }
    }
    @Test public void exactFiveRegularMembersEmitOnlyExecutable() throws Exception {
        assertArrayEquals(elf(), parse(gzip(validTar())));
    }
    @Test public void immutableProductionPinCannotBeReplacedBySyntheticDigest() throws Exception {
        try { CpaArchive.extract(new ByteArrayInputStream(gzip(validTar())), new ByteArrayOutputStream(), CpaArchive.NEVER); fail(); }
        catch (IOException expected) { assertEquals("archive_digest", expected.getMessage()); }
    }
    @Test public void traversalAbsoluteAlternateAndMissingNamesFail() throws Exception {
        for (String name : new String[]{"../cli-proxy-api", "/cli-proxy-api", "./cli-proxy-api", "dir/cli-proxy-api", "other"}) {
            String[] names = NAMES.clone(); names[0] = name; rejects(gzip(tar(names, '0', elf())));
        }
        rejects(gzip(tar(Arrays.copyOf(NAMES, 4), '0', elf())));
    }
    @Test public void allLinksDirectoriesSpecialsAndExtensionsFail() throws Exception {
        for (char type : new char[]{'1', '2', '3', '4', '5', '6', '7', 'x', 'g', 'L', 'K', 'S', 'z'})
            rejects(gzip(tar(NAMES, type, elf())));
        byte[] h = validTar(); put(h, 157, "LICENSE"); checksum(h); rejects(gzip(h));
    }
    @Test public void duplicateAndExtraMembersFail() throws Exception {
        String[] duplicate = NAMES.clone(); duplicate[4] = "LICENSE"; rejects(gzip(tar(duplicate, '0', elf())));
        List<String> names = new ArrayList<>(Arrays.asList(NAMES)); names.add("extra");
        rejects(gzip(tar(names.toArray(new String[0]), '0', elf())));
    }
    @Test public void headerChecksumNumbersPrefixAndSignatureFail() throws Exception {
        byte[] b = validTar(); b[0] ^= 1; rejects(gzip(b));
        for (int offset : new int[]{100, 108, 116, 124, 136, 329, 337}) {
            b = validTar(); b[offset] = (byte) 128; checksum(b); rejects(gzip(b));
        }
        b = validTar(); b[345] = 'x'; checksum(b); rejects(gzip(b));
        b = validTar(); b[257] = 'x'; checksum(b); rejects(gzip(b));
        b = validTar(); b[263] = '9'; checksum(b); rejects(gzip(b));
        b = validTar(); b[10] = 0; b[11] = 'x'; checksum(b); rejects(gzip(b));
    }
    @Test public void nonzeroPaddingEndMarkerAndTailFail() throws Exception {
        byte[] b = validTar(); b[512 + 128] = 1; rejects(gzip(b));
        b = validTar(); b[b.length - 1024] = 1; rejects(gzip(b));
        b = validTar(); b[b.length - 512] = 1; rejects(gzip(b));
        b = Arrays.copyOf(validTar(), validTar().length + 512); b[b.length - 1] = 1; rejects(gzip(b));
    }
    @Test public void truncationAtHeaderBodyPaddingAndTailFails() throws Exception {
        byte[] b = validTar();
        for (int length : new int[]{1, 511, 512, 513, 639, 640, 1023, b.length - 1})
            rejects(gzip(Arrays.copyOf(b, length)));
        b = gzip(validTar());
        for (int length : new int[]{0, 1, 9, 10, b.length / 2, b.length - 1}) rejects(Arrays.copyOf(b, length));
    }
    @Test public void gzipCrcSizeTrailerAndConcatenationFail() throws Exception {
        byte[] b = gzip(validTar()); b[b.length - 8] ^= 1; rejects(b);
        b = gzip(validTar()); b[b.length - 4] ^= 1; rejects(b);
        b = gzip(validTar()); byte[] trailing = Arrays.copyOf(b, b.length + 1); trailing[b.length] = 1; rejects(trailing);
        ByteArrayOutputStream joined = new ByteArrayOutputStream(); joined.write(b); joined.write(b); rejects(joined.toByteArray());
        b = gzip(validTar()); b[3] |= (byte) 128; rejects(b);
    }
    @Test public void elfWrongArchitectureEndianClassInterpreterAndBoundsFail() throws Exception {
        for (int field : new int[]{0, 4, 5, 6, 18, 20, 52, 54, 56}) {
            byte[] b = elf(); b[field] ^= 1; rejects(gzip(tar(NAMES, '0', b)));
        }
        byte[] b = elf(); b[64] = 3; rejects(gzip(tar(NAMES, '0', b)));
        b = elf(); b[39] = (byte) 128; rejects(gzip(tar(NAMES, '0', b)));
        b = elf(); b[96] = (byte) 255; rejects(gzip(tar(NAMES, '0', b)));
    }
    @Test public void declaredBinaryAndDocumentationLimitPlusOneRejectBeforePayload() throws Exception {
        rejects(gzip(header("cli-proxy-api", CpaArchive.BINARY_LIMIT + 1, '0')));
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        tar.write(header("LICENSE", CpaArchive.DOC_LIMIT + 1, '0')); rejects(gzip(tar.toByteArray()));
    }
    @Test public void documentExactBoundaryAcceptedWithoutDocumentOutput() throws Exception {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        for (String name : NAMES) {
            byte[] b = name.equals("cli-proxy-api") ? elf() : new byte[(int) CpaArchive.DOC_LIMIT];
            tar.write(header(name, b.length, '0')); tar.write(b); tar.write(new byte[(512 - b.length % 512) % 512]);
        }
        tar.write(new byte[1024]); assertArrayEquals(elf(), parse(gzip(tar.toByteArray())));
    }
    private static final class Zeros extends InputStream {
        long left; Zeros(long length) { left = length; }
        @Override public int read() { if (left == 0) return -1; left--; return 0; }
        @Override public int read(byte[] b, int off, int len) {
            if (left == 0) return -1; int n = (int) Math.min(left, len); Arrays.fill(b, off, off + n, (byte) 0); left -= n; return n;
        }
    }
    @Test public void compressedAndDecompressedStreamCapsExactAndPlusOne() throws Exception {
        for (long cap : new long[]{CpaArchive.COMPRESSED_LIMIT, CpaArchive.TAR_LIMIT, CpaArchive.BINARY_LIMIT}) {
            for (int extra : new int[]{0, 1}) {
                CpaArchive.Limited in = new CpaArchive.Limited(new Zeros(cap + extra), cap, CpaArchive.NEVER);
                byte[] block = new byte[8192]; boolean rejected = false;
                try { while (in.read(block) != -1) {} } catch (IOException expected) { rejected = true; }
                assertEquals(extra == 1, rejected);
            }
        }
    }
    @Test public void cancellationNeverReturnsSuccess() throws Exception {
        byte[] b = gzip(validTar());
        try { CpaArchive.parse(new ByteArrayInputStream(b), new ByteArrayOutputStream(), () -> true, digest(b)); fail(); }
        catch (IOException expected) { assertEquals("cancelled", expected.getMessage()); }
    }
    @Test public void tarMagicAcceptsExactlyPosixAndGnuForms() {
        byte[] h = new byte[512];
        byte[] posix = {'u','s','t','a','r',0,'0','0'};
        byte[] gnu = {'u','s','t','a','r',' ',' ',0};
        System.arraycopy(posix, 0, h, 257, 8); assertTrue(CpaArchive.tarMagic(h));
        System.arraycopy(gnu, 0, h, 257, 8); assertTrue(CpaArchive.tarMagic(h)); // real upstream v8.1.18 archive
        byte[][] bad = {
            {'u','s','t','a','r',0,' ',0},   // mixed
            {'u','s','t','a','r',' ','0','0'},
            {'u','s','t','a','r',0,'0','1'},
            {'u','s','t','a','x',' ',' ',0},
            {0,0,0,0,0,0,0,0}};
        for (byte[] b : bad) { System.arraycopy(b, 0, h, 257, 8); assertFalse(CpaArchive.tarMagic(h)); }
    }
}
