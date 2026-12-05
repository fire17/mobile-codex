# Mobile Codex

A tiny Android app (arm64, Android 7+) that runs the OpenAI Codex CLI in a background Alpine Linux userland (proot), behind a simple native UI.

- On launch it sets up Linux and installs the newest Codex automatically, then shows **Sign in with ChatGPT**.
- Sign-in runs `codex login` in the background and opens the auth page in a browser tab; the OAuth redirect to `localhost:1455` reaches Codex on the device. If that fails it falls back to device-code login.
- After sign-in, a minimal chat sends each message to `codex exec` (resuming the last session).
- **Accounts:** the launch screen lists every connected ChatGPT account (plan + 5-hour/weekly bars); tap one for its home and chat, **+ Add account** to sign in another, long-press to sign out & remove. Each account is a real Linux user `codex<N>` (uid 10000+N, home `/home/codex<N>`) and every Codex process of that account runs as that user (proot `-i uid:gid`, `HOME` + `CODEX_HOME` in its home), sharing the one Codex binary. An existing single-account login moves into `codex1` automatically.
- Long-press the title for a debug terminal (as the open account's user, or root on the accounts screen). Built only in GitHub Actions; the latest APK is on the `latest` release.
