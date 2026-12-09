package dev.mobilecodex;

import org.junit.Test;
import static org.junit.Assert.*;

/** Pure helpers only: the file IO path needs an Android Context and is exercised on device. */
public class CpaInstallLogTest {
    @Test public void cleanKeepsOneLineAndStripsControls() {
        assertEquals("a b c", CpaInstallLog.clean("a\nb\rc"));
        assertEquals("x y", CpaInstallLog.clean("x\ty"));
        assertEquals("bell?end", CpaInstallLog.clean("bell\u0007end"));
        assertEquals("plain text · 123", CpaInstallLog.clean("plain text · 123"));
    }
    @Test public void failureCodeKeepsOnlyFixedCodes() {
        assertEquals("download_status", CpaRuntime.failureCode(new java.io.IOException("download_status")));
        assertEquals("ownership_setup", CpaRuntime.failureCode(new java.io.IOException("ownership_setup")));
        assertEquals("CPA_STALE_REQUEST", CpaRuntime.failureCode(new IllegalStateException("CPA_STALE_REQUEST")));
        // Free text, paths or values never pass through.
        assertEquals("IOException", CpaRuntime.failureCode(new java.io.IOException("open failed: /data/user/0/x/secret EACCES")));
        assertEquals("IOException", CpaRuntime.failureCode(new java.io.IOException((String) null)));
        assertEquals("RuntimeException", CpaRuntime.failureCode(new RuntimeException("CPA_SYNTHETIC key=abc")));
    }
}
