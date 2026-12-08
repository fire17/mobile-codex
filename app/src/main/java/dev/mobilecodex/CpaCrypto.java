package dev.mobilecodex;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Pure-Java authenticated envelope primitive. No key generation or plaintext fallback. */
final class CpaCrypto {
    private CpaCrypto() {}
    static byte[] aad(int profile, String generation) throws GeneralSecurityException {
        if (profile <= 0 || !uuid(generation)) throw new GeneralSecurityException("CPA_INVALID_IDENTITY");
        return ("CPA_CUSTODY_V1\n" + profile + "\n" + generation).getBytes(StandardCharsets.UTF_8);
    }
    static boolean uuid(String value) {
        if (value == null) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException e) { return false; }
    }
    static byte[] seal(SecretKey key, int profile, String generation, byte[] plain) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key);
        c.updateAAD(aad(profile, generation));
        byte[] encrypted = c.doFinal(plain), iv = c.getIV();
        if (iv.length != 12) throw new GeneralSecurityException("CPA_INVALID_ENVELOPE");
        byte[] result = new byte[12 + encrypted.length];
        System.arraycopy(iv, 0, result, 0, 12);
        System.arraycopy(encrypted, 0, result, 12, encrypted.length);
        return result;
    }
    static byte[] open(SecretKey key, int profile, String generation, byte[] envelope) throws GeneralSecurityException {
        if (envelope == null || envelope.length < 28 || envelope.length > 16384)
            throw new GeneralSecurityException("CPA_INVALID_ENVELOPE");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Arrays.copyOf(envelope, 12)));
        c.updateAAD(aad(profile, generation));
        return c.doFinal(envelope, 12, envelope.length - 12);
    }
}
