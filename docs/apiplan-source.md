# APIPlan source in Mobile Codex (branch mobile-codex-api-plan)

- File: `app/src/main/assets/apiplan-source.tar`, source tree `4ba734f3e56c90a98fbe7f1cf07fcdefcb48f744`,
  SHA256 `20988ca69403d0135e532ce25781e1a62b86720c1a25b57dadec1fd9beef78c4`.
- Content and privacy confirmed by the APIPlan owner; re-scanned independently before commit. Source only: no Git history,
  no private audit reports.
- On the phone (migrate.sh step 12): root checks the SHA256 (any other bytes are refused), unpacks read-only to
  `/opt/apiplan`, then each account installs its own commands (`~/.local/bin`) and state (`~/.apiplan`) as its own user.
  No login is copied or changed; Ollama and Kimi stay unconfigured.
- CI: `.github/workflows/apiplan-smoke.yml` runs that exact path in musl proot as two synthetic accounts.
- Builds of this branch are artifact-only (no release, prerelease or tag) until a real-phone check passes.
- If any byte changes, it needs a new export from the owner, review and retest. Never edit the tar.
