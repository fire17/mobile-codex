package dev.mobilecodex;

/**
 * Codex 0.174's "🔒 This conversation is open in another app — Close it there and press R to continue here." screen
 * (tui/src/chatwidget/read_only.rs ReadOnlyThread::ExternalWriter). The TUI shows it when its thread/resume fails
 * with "thread <id> already has an active writer" (rollout/src/writer_lock.rs: an flock on
 * $CODEX_HOME/thread-writer-locks/<id>.lock held by ANOTHER codex process). While it is up the composer is gone, so
 * anything pasted into the pane is lost. Pure logic (JVM unit-tested in LockScreenTest); TmuxEngine acts on it.
 */
final class LockScreen {
    static final String TEXT = "This conversation is open in another app";
    static final String HINT = "press R to continue here";

    static final int NONE = 0;            // not locked
    static final int WAIT = 1;            // locked, a recovery step is in flight: give it time
    static final int RETRY = 2;           // release duplicate holders, then send `r` (never `f`: fork = a new conversation)
    static final int RELAUNCH_REMOTE = 3; // the TUI is its own writer and the live server owns the thread: rejoin it as --remote
    static final int GIVE_UP = 4;         // say so in the chat (never a silent hang)

    static final int MAX_ATTEMPTS = 4;
    /** The only key ever sent for this screen. NEVER "f" (fork makes a new conversation). */
    static final String RETRY_KEY = "r";

    /**
     * Guest shell script printing the PIDs (one per line) of processes that hold an open fd on the thread's writer
     * lock file ($CODEX_HOME/thread-writer-locks/<id>.lock). $1 = thread id, $2 = pid to skip (the pane's own TUI).
     */
    static final String HOLDERS = "for p in /proc/[0-9]*; do q=${p#/proc/}; [ \"$q\" = \"$2\" ] && continue; "
            // skip the pane's own process tree (tmux starts each pane in its own session: session id == pane pid)
            + "s=$(cat $p/stat 2>/dev/null); s=${s##*) }; set -- \"$1\" \"$2\" $s; sid=$6; set -- \"$1\" \"$2\"; [ \"$sid\" = \"$2\" ] && continue; "
            + "for f in $p/fd/*; do case \"$(readlink \"$f\" 2>/dev/null)\" in *thread-writer-locks/\"$1\".lock*) "
            + "echo \"$q $(tr '\\000' ' ' < $p/cmdline 2>/dev/null)\"; break;; esac; done; done 2>/dev/null";

    /** Plain numeric PIDs (first column) from {@link #HOLDERS} output; anything else is never passed to kill. */
    static java.util.List<String> pids(String out) {
        java.util.List<String> l = new java.util.ArrayList<>();
        if (out == null) return l;
        for (String s : out.split("\n")) {
            s = s.trim();
            int sp = s.indexOf(' ');
            String pid = sp < 0 ? s : s.substring(0, sp);
            if (pid.matches("[1-9][0-9]{0,8}") && !l.contains(pid)) l.add(pid);
        }
        return l;
    }

    /**
     * Which holders to release (codex processes outside the pane's own tree holding the thread's writer flock).
     * A --remote pane: its server's thread/resume failed, so whoever holds the flock is NOT that server -> a second
     * owner; release it (app-server or stray TUI alike). An in-process pane: the account's app-server holding the
     * thread is the legitimate live owner (it serves the chat) -> spare it; the pane rejoins it (RELAUNCH_REMOTE).
     */
    static java.util.List<String> toRelease(String holdersOut, boolean includeServers) {
        java.util.List<String> l = new java.util.ArrayList<>();
        if (holdersOut == null) return l;
        for (String line : holdersOut.split("\n")) {
            line = line.trim();
            int sp = line.indexOf(' ');
            String pid = sp < 0 ? line : line.substring(0, sp);
            String cmd = sp < 0 ? "" : line.substring(sp + 1);
            if (!pid.matches("[1-9][0-9]{0,8}") || l.contains(pid)) continue;
            if (!cmd.contains("codex")) continue;   // only codex processes take thread writer locks
            if (!includeServers && cmd.contains("app-server")) continue;
            l.add(pid);
        }
        return l;
    }

    /** Guest script: TERM the literal PIDs, then KILL any that are still alive 2 s later. */
    static String releaseScript(java.util.List<String> pids) {
        StringBuilder p = new StringBuilder();
        for (String x : pids) if (x.matches("[1-9][0-9]{0,8}")) p.append(' ').append(x);
        if (p.length() == 0) return "true";
        return "kill" + p + " 2>/dev/null; sleep 2; kill -9" + p + " 2>/dev/null; true";
    }

    private LockScreen() {}

    /** True when the lock notice is on the CURRENT screen (last lines only: scrollback can keep an old copy). */
    static boolean shows(String pane) {
        if (pane == null || pane.isEmpty()) return false;
        String[] l = pane.split("\n");
        int seen = 0;
        for (int i = l.length - 1; i >= 0 && seen < 12; i--) {
            String s = l[i].trim();
            if (s.isEmpty()) continue;
            seen++;
            if (s.contains(TEXT) || s.toLowerCase().contains(HINT.toLowerCase())) return true;
        }
        return false;
    }

    /** Gap before the next attempt: 3 s, 6 s, 9 s, … (the other holder may need a moment to let go). */
    static long gap(int attempts) { return 3000L + 3000L * attempts; }

    /**
     * @param locked     the lock notice is on screen
     * @param remote     the pane runs `codex resume <id> --remote unix://` (a client of the account's live server)
     * @param liveOk     this conversation may use the live server (Simple engine, live on, thread id known)
     * @param attempts   recovery steps already taken for this lock
     * @param sinceLast  ms since the last step
     */
    static int decide(boolean locked, boolean remote, boolean liveOk, int attempts, long sinceLast) {
        if (!locked) return NONE;
        if (attempts >= MAX_ATTEMPTS) return GIVE_UP;
        if (attempts > 0 && sinceLast < gap(attempts - 1)) return WAIT;
        // an in-process TUI (`codex resume --no-daemon`) loses the flock to the live server that loaded the thread for
        // the chat: the fix is to join that server, not to fight it. First try only; later tries just retry.
        if (!remote && liveOk && attempts == 0) return RELAUNCH_REMOTE;
        return RETRY;
    }
}
