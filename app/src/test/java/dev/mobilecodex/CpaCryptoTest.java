package dev.mobilecodex;

import org.junit.Test;
import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Synthetic JVM proof of the primitive, NOT proof of Android Keystore. */
public class CpaCryptoTest {
    private static final String GEN = "b3a1ef77-1fac-4ad1-b6ef-6ce38b0b32e4";
    private static SecretKey key() throws Exception { KeyGenerator k = KeyGenerator.getInstance("AES"); k.init(256); return k.generateKey(); }
    @Test public void roundTripAndRandomIv() throws Exception {
        SecretKey key = key(); byte[] plain = "CPA_SYNTHETIC_CUSTODY_ONLY".getBytes(StandardCharsets.UTF_8);
        byte[] a = CpaCrypto.seal(key, 1, GEN, plain), b = CpaCrypto.seal(key, 1, GEN, plain);
        assertArrayEquals(plain, CpaCrypto.open(key, 1, GEN, a)); assertFalse(Arrays.equals(a, b));
        assertFalse(new String(a, StandardCharsets.UTF_8).contains("CPA_SYNTHETIC_CUSTODY_ONLY"));
    }
    @Test public void profileGenerationAndKeyAreAuthenticated() throws Exception {
        SecretKey key = key(); byte[] a = CpaCrypto.seal(key, 1, GEN, new byte[]{1, 2, 3});
        rejects(() -> CpaCrypto.open(key, 2, GEN, a));
        rejects(() -> CpaCrypto.open(key, 1, "cc788ea9-62ab-405f-ae22-6b157ec25eef", a));
        SecretKey other = key(); rejects(() -> CpaCrypto.open(other, 1, GEN, a));
    }
    @Test public void everyByteTamperAndTruncationFails() throws Exception {
        SecretKey key = key(); byte[] a = CpaCrypto.seal(key, 1, GEN, new byte[]{4, 5, 6, 7});
        for (int i = 0; i < a.length; i++) { byte[] tampered = a.clone(); tampered[i] ^= 1; rejects(() -> CpaCrypto.open(key, 1, GEN, tampered)); }
        for (int size = 0; size < a.length; size++) { byte[] truncated = Arrays.copyOf(a, size); rejects(() -> CpaCrypto.open(key, 1, GEN, truncated)); }
        rejects(() -> CpaCrypto.open(key, 1, GEN, null));
    }
    @Test public void invalidAssociatedIdentityFailsBeforeUse() throws Exception {
        SecretKey key = key();
        rejects(() -> CpaCrypto.seal(key, 0, GEN, new byte[]{1}));
        rejects(() -> CpaCrypto.seal(key, 1, "CPA_SYNTHETIC_NOT_UUID", new byte[]{1}));
    }
    private interface Checked { void run() throws Exception; }
    private static void rejects(Checked action) throws Exception {
        try { action.run(); fail("Expected authenticated-envelope rejection"); }
        catch (GeneralSecurityException expected) { assertNotNull(expected); }
    }
}
