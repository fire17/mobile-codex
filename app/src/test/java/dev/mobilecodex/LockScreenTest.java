package dev.mobilecodex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LockScreenTest {
    /** Tami's real screen (AC296512), Codex 0.174.0. */
    static final String TAMI = "› Snake heart event ❤️ received at 2026-12-06T09:22:35.922Z (UTC). Reply in this conversation with the heart and its timestamp.\n"
            + "\n"
            + "• ❤️ Received at 09:22:35.922 UTC.\n"
            + "\n"
            + "Worked for 1s • 09:22\n"
            + "\n"
            + "🔒  This conversation is open in another app                                          r to retry\n"
            + "Close it there and press R to continue here.\n"
            + "\n"
            + "r retry   f fork   ←/esc command center   ^c/q exit   ^t transcript\n";

    static final String NORMAL = "› Snake heart event ❤️ received\n\n• ❤️ Received at 09:22:35.922 UTC.\n\n"
            + "› Ask Codex to do anything\n\n  gpt-5.5 high · 100% left · ~/work\n";

    @Test public void detectsTamisLockScreen() { assertTrue(LockScreen.shows(TAMI)); }

    @Test public void detectsNarrowLayout() {
        // 60-column snapshot (external_writer_command_center_60): the hint line alone also counts
        assertTrue(LockScreen.shows("🔒   This conversation is open in another app  r to retry\n"));
        assertTrue(LockScreen.shows("blah\nClose it there and press R to continue here.\n"));
    }

    @Test public void normalPromptIsNotLocked() {
        assertFalse(LockScreen.shows(NORMAL));
        assertFalse(LockScreen.shows(""));
        assertFalse(LockScreen.shows(null));
    }

    @Test public void oldCopyInScrollbackIsIgnored() {
        StringBuilder sb = new StringBuilder(TAMI);
        for (int i = 0; i < 14; i++) sb.append("line ").append(i).append('\n');
        sb.append(NORMAL);
        assertFalse(LockScreen.shows(sb.toString()));
    }

    @Test public void notLockedMeansNothing() {
        assertEquals(LockScreen.NONE, LockScreen.decide(false, true, true, 0, 0));
        assertEquals(LockScreen.NONE, LockScreen.decide(false, false, true, 3, 99999));
    }

    @Test public void inProcessTuiRejoinsTheLiveServerFirst() {
        assertEquals(LockScreen.RELAUNCH_REMOTE, LockScreen.decide(true, false, true, 0, 0));
        // after that, plain retries
        assertEquals(LockScreen.RETRY, LockScreen.decide(true, false, true, 1, 10000));
    }

    @Test public void remoteTuiOrNoLiveServerRetriesWithR() {
        assertEquals(LockScreen.RETRY, LockScreen.decide(true, true, true, 0, 0));
        assertEquals(LockScreen.RETRY, LockScreen.decide(true, false, false, 0, 0));
    }

    @Test public void backsOffBetweenAttempts() {
        assertEquals(LockScreen.WAIT, LockScreen.decide(true, true, true, 1, 1000));
        assertEquals(LockScreen.RETRY, LockScreen.decide(true, true, true, 1, LockScreen.gap(0)));
        assertEquals(LockScreen.WAIT, LockScreen.decide(true, true, true, 2, LockScreen.gap(1) - 1));
    }

    @Test public void givesUpLoudlyAfterMaxAttempts() {
        assertEquals(LockScreen.GIVE_UP, LockScreen.decide(true, true, true, LockScreen.MAX_ATTEMPTS, 999999));
    }

    @Test public void holderPidsAreStrictlyNumeric() {
        assertEquals(java.util.Arrays.asList("1234", "99"), LockScreen.pids("1234 codex resume x\n 99 \n1234\nself\n-1\n0\n12;rm -rf /\n\n"));
        assertTrue(LockScreen.pids(null).isEmpty());
        assertTrue(LockScreen.HOLDERS.contains("thread-writer-locks/"));
    }

    static final String HOLDERS_OUT = "4100 /usr/local/bin/codex app-server --listen unix:// \n"
            + "4200 /usr/local/bin/codex resume 01a24a63-848c-71c2-9fc4-67981cd2b534 --no-daemon -s danger-full-access -a never \n"
            + "4300 sleep 86400\n"
            + "abc codex resume\n";

    @Test public void releasesEveryCodexHolderButNothingElse() {
        assertEquals(java.util.Arrays.asList("4100", "4200"), LockScreen.toRelease(HOLDERS_OUT, true));
        assertTrue(LockScreen.toRelease(null, true).isEmpty());
    }

    @Test public void inProcessPaneSparesTheLiveAppServer() {
        assertEquals(java.util.Collections.singletonList("4200"), LockScreen.toRelease(HOLDERS_OUT, false));
    }

    @Test public void releaseKillsOnlyLiteralPids() {
        assertEquals("kill 4100 4200 2>/dev/null; sleep 2; kill -9 4100 4200 2>/dev/null; true",
                LockScreen.releaseScript(java.util.Arrays.asList("4100", "4200", "1;reboot", "-1")));
        assertEquals("true", LockScreen.releaseScript(java.util.Collections.<String>emptyList()));
    }

    @Test public void neverForks() {
        // no decision ever maps to the fork key: the only keys the engine sends for a lock are "r"
        for (int a = 0; a <= LockScreen.MAX_ATTEMPTS; a++)
            for (boolean r : new boolean[]{true, false})
                for (boolean l : new boolean[]{true, false}) {
                    int d = LockScreen.decide(true, r, l, a, 999999);
                    assertTrue(d == LockScreen.RETRY || d == LockScreen.RELAUNCH_REMOTE || d == LockScreen.GIVE_UP);
                }
        assertEquals("r", LockScreen.RETRY_KEY);
    }
}
