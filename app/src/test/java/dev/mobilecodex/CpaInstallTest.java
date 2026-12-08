package dev.mobilecodex;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

/** Pure helper coverage only: no download, Android install, promotion or runtime proof. */
public class CpaInstallTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    @Test public void publicHttpsOriginsOnlyNoUserInfoFragmentsOrAlternatePort() throws Exception {
        assertTrue(CpaInstall.allowed(new URL(CpaInstall.SOURCE)));
        assertTrue(CpaInstall.allowed(new URL("https://release-assets.githubusercontent.com/synthetic?synthetic=value")));
        assertTrue(CpaInstall.allowed(new URL("https://objects.githubusercontent.com/synthetic")));
        for (String bad : new String[]{"http://github.com/synthetic", "https://github.com:444/synthetic",
                "https://synthetic@github.com/synthetic", "https://github.com/synthetic#fragment",
                "https://github.com.synthetic.invalid/synthetic", "https://127.0.0.1/synthetic",
                "https://example.invalid/synthetic"}) assertFalse(CpaInstall.allowed(new URL(bad)));
    }
    @Test public void cleanupDeletesOnlyExactOwnedStageFilesNotOldInstallOrOtherProfile() throws Exception {
        File sentinel = temporary.newFile("synthetic-old-install");
        try (FileOutputStream out = new FileOutputStream(sentinel)) { out.write("synthetic-unchanged".getBytes(StandardCharsets.US_ASCII)); }
        File otherProfile = temporary.newFile("synthetic-other-profile");
        File stageDirectory = temporary.newFolder("synthetic-stage");
        CpaInstall.Stage stage = new CpaInstall.Stage(stageDirectory);
        assertTrue(stage.archive.createNewFile()); assertTrue(stage.binary.createNewFile());
        long before = sentinel.length(); stage.close();
        assertFalse(stageDirectory.exists()); assertEquals(before, sentinel.length()); assertTrue(otherProfile.exists());
    }
    @Test public void cleanupDoesNotWildcardDeleteUnexpectedFiles() throws Exception {
        File directory = temporary.newFolder("synthetic-stage");
        File unexpected = new File(directory, "synthetic-unexpected"); assertTrue(unexpected.createNewFile());
        try { new CpaInstall.Stage(directory).close(); fail(); }
        catch (java.io.IOException expected) { assertEquals("staging_cleanup", expected.getMessage()); }
        assertTrue(unexpected.exists());
    }
    @Test public void cancellationIsLatchedAndNeverClearedByNavigation() throws Exception {
        CpaInstall.Job job = new CpaInstall.Job(); assertFalse(job.cancelled()); job.cancel(); assertTrue(job.cancelled());
        try { CpaArchive.check(job); fail(); }
        catch (java.io.IOException expected) { assertEquals("cancelled", expected.getMessage()); }
    }
    @Test public void designedDiskBudgetIncludesArchiveStageAndSecondExecutable() {
        assertEquals(209715200L, CpaInstall.REQUIRED_FREE_BYTES);
        assertTrue(CpaInstall.REQUIRED_FREE_BYTES > CpaInstall.DOWNLOAD_BYTES + 2 * CpaInstall.EXECUTABLE_BYTES);
    }
}
