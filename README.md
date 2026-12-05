# Mobile Codex

A tiny Android app (arm64, Android 7+) that runs the OpenAI Codex CLI in a background Alpine Linux userland (proot), behind a simple native UI.

- On launch it sets up Linux and installs the newest Codex automatically, then shows **Sign in with ChatGPT**.
- Sign-in runs `codex login` in the background and opens the auth page in a browser tab; the OAuth redirect to `localhost:1455` reaches Codex on the device. If that fails it falls back to device-code login.
- After sign-in, a minimal chat sends each message to `codex exec` (resuming the last session).
- Long-press the title for a debug terminal. Built only in GitHub Actions; the latest APK is on the `latest` release.
