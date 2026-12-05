# Mobile Codex

A tiny Android app (arm64, Android 7+) that runs the OpenAI Codex CLI in a real Alpine Linux userland via proot, inside a built-in terminal.

- First launch downloads and verifies the Alpine minirootfs, then installs the newest Codex release.
- Login: tap **LOGIN** (runs `codex login --device-auth`). Auth URLs printed in the terminal, or opened via `$BROWSER`/`xdg-open`, open in an in-app browser with a copy-code button and an "Open in browser" fallback.
- Built only in GitHub Actions; the latest APK is attached to the `latest` release.
