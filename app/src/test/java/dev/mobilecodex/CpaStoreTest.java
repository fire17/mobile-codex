package dev.mobilecodex;

import org.junit.Test;
import static org.junit.Assert.*;

/** Record invariants only. Android custody/lifecycle/permissions need actual device evidence. */
public class CpaStoreTest {
    private static final String GEN = "b3a1ef77-1fac-4ad1-b6ef-6ce38b0b32e4";
    private static final String ID = "cc788ea9-62ab-405f-ae22-6b157ec25eef";
    @Test public void immutableRecordHasSafeRepresentation() {
        CpaStore.Record r = new CpaStore.Record(1, GEN, ID, "CPA_SYNTHETIC_MANAGEMENT", "CPA_SYNTHETIC_CLIENT");
        assertEquals(1, r.n); assertEquals(GEN, r.generation); assertEquals(ID, r.serverId);
        assertFalse(r.toString().contains(r.managementKey)); assertFalse(r.toString().contains(r.clientKey));
        assertFalse(r.toString().contains(r.serverId));
    }
    @Test public void invalidRecordFailsWithAllowlistedErrorAndNoCause() {
        try { new CpaStore.Record(1, GEN, ID, "CPA_SYNTHETIC_INVALID\n", "CPA_SYNTHETIC_CLIENT"); fail(); }
        catch (CpaStore.Failure e) {
            assertEquals(CpaStore.Reason.INVALID_RECORD, e.reason);
            assertEquals("CPA_INVALID_RECORD", e.getMessage()); assertNull(e.getCause());
            assertFalse(e.toString().contains("CPA_SYNTHETIC"));
        }
    }
    @Test public void identityMustBeCanonicalOpaqueUuidAndPositiveProfile() {
        invalid(0, GEN, ID); invalid(1, "CPA_SYNTHETIC_LABEL", ID); invalid(1, GEN, "CPA_SYNTHETIC_LABEL");
    }
    @Test public void absentAndClearedTombstoneHaveNoLiveArtifacts() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("CPA_SYNTHETIC_CUSTODY_");
        try {
            assertFalse(CpaStore.hasArtifacts(dir.toFile(), 1));
            java.nio.file.Path record = dir.resolve("profile-1.enc");
            java.nio.file.Files.write(record, new byte[]{0x43, 0x50, 0x41, 0x30});
            byte[] before = java.nio.file.Files.readAllBytes(record);
            assertFalse(CpaStore.hasArtifacts(dir.toFile(), 1)); assertArrayEquals(before, java.nio.file.Files.readAllBytes(record));
            assertEquals(1, dir.toFile().list().length);
        } finally { remove(dir); }
    }
    @Test public void invalidRecordBackupNewOrRejectionAreLiveWithoutDecrypting() throws Exception {
        for (String name : new String[]{"profile-1.enc", "profile-1.enc.bak", "profile-1.enc.new", "rejected-1-" + GEN}) {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("CPA_SYNTHETIC_CUSTODY_");
            try {
                java.nio.file.Path path = dir.resolve(name); java.nio.file.Files.write(path, new byte[]{0x43, 0x50, 0x41, 0x31});
                assertTrue(CpaStore.hasArtifacts(dir.toFile(), 1));
                assertArrayEquals(new byte[]{0x43, 0x50, 0x41, 0x31}, java.nio.file.Files.readAllBytes(path));
            } finally { remove(dir); }
        }
    }
    @Test public void unrelatedProfileAndDurableTargetAreNotAbsentProfileArtifacts() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("CPA_SYNTHETIC_CUSTODY_");
        try {
            java.nio.file.Files.write(dir.resolve("profile-2.enc"), new byte[]{1});
            java.nio.file.Files.write(dir.resolve("target-loopback-18318-" + ID + ".gate"), new byte[]{2});
            assertFalse(CpaStore.hasArtifacts(dir.toFile(), 1)); assertTrue(CpaStore.hasArtifacts(dir.toFile(), 2));
            assertTrue(CpaStore.hasArtifacts(dir.toFile(), 0));
        } finally { remove(dir); }
    }
    private static void remove(java.nio.file.Path dir) throws Exception {
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(dir)) {
            for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator)
                java.nio.file.Files.deleteIfExists(file);
        }
    }
    private static void invalid(int n, String gen, String id) {
        try { new CpaStore.Record(n, gen, id, "CPA_SYNTHETIC_MANAGEMENT", "CPA_SYNTHETIC_CLIENT"); fail(); }
        catch (CpaStore.Failure e) { assertEquals(CpaStore.Reason.INVALID_RECORD, e.reason); }
    }
}
