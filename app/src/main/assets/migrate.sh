#!/bin/sh
# Mobile Codex in-place rootfs migrations: the single source used by the app (Migrations.java) and by CI.
# Every step is idempotent and never reads or changes the CONTENT of any auth.json, profiles.json,
# sessions/ or work/ (ownership metadata may be normalized).
#   migrate.sh latest              print the latest schema number
#   migrate.sh root <n> [N...]     root step n (N... = account numbers)
#   migrate.sh user <n>            account step n, run as the account's user (HOME/CODEX_HOME set)
#   migrate.sh create <N>          create user codex<N> (idempotent)             -> MC_OK uid:gid
#   migrate.sh adopt-root          move the pre-accounts /root login into codex1  -> MC_OK uid:gid
#   migrate.sh repair <N>          ownership repair of /home/codex<N>, as root     -> MC_ROOT_OK
#   migrate.sh host                install/verify codex-code-mode-host next to codex -> MC_HOST_OK
#   migrate.sh open [N...]         install the xdg-open shim (+ per-account outbox)   -> MC_OPEN_OK
#   migrate.sh apiplan             unpack the APK's pinned APIPlan source to /opt/apiplan, read-only -> MC_APIPLAN_OK
#   migrate.sh user 12             (as an account) install that account's own APIPlan commands
LATEST=12
cmd="$1"; [ $# -gt 0 ] && shift

ensure_user() {
  N=$1; U=codex$N; H=/home/$U; ID=$((10000 + N))
  chmod 1777 /tmp; [ -f /usr/local/bin/codex ] && chmod 755 /usr/local/bin/codex; mkdir -p /home
  if ! id -u $U >/dev/null 2>&1; then
    grep -q "^$U:" /etc/group || addgroup -g $ID $U
    adduser -D -h $H -s /bin/sh -u $ID -G $U $U
  fi
  mkdir -p $H/.codex $H/work $H/.tmp
}

finish_user() {
  C=$H/.codex/config.toml
  if ! grep -qs '^sandbox_mode' $C; then
    { echo 'sandbox_mode = "danger-full-access"'; cat $C 2>/dev/null || true; } > $C.new; mv $C.new $C
  fi
  stamp_home; chown -R $ID:$ID $H || true; chmod 700 $H || true
  echo "MC_OK $(id -u $U):$(id -g $U)"
}

# proot USERLAND keeps ownership in "<dir>/.proot-meta-file.<name>" ("<octal mode>\n<uid>\n<gid>\n").
# chown/chmod only UPDATE an existing record (fake_id0/chown.c:59-60, chmod.c:86-87); a path WITHOUT one is
# "owned by whoever asks, 0755" (helper_functions.c read_meta_file), i.e. readable by every account.
# So the repair writes the missing (or root-owned, left by root-side mkdir/adduser) records itself, as root
# inside the guest (the same files proot reads), before chown/chmod.
# (proot gives the record it creates a record of its own: drop that one, it describes nothing)
meta_rec() { printf '%s\n%s\n%s\n' "$2" "$3" "$3" > "${1%/*}/.proot-meta-file.${1##*/}"
  mm="${1%/*}/.proot-meta-file..proot-meta-file.${1##*/}"; [ ! -e "$mm" ] || rm -f "$mm"; }

stamp_home() {
  meta_rec /home 755 0
  meta_rec $H 700 $ID
  # paths whose record names another owner (batched: one awk per find chunk) + paths with no record at all
  { find $H -mindepth 1 -type f -name '.proot-meta-file.*' -exec awk -v id=$ID 'FNR==2 && $1!=id {
        n=FILENAME; sub(/.*\/\.proot-meta-file\./, "", n); if (n ~ /^\.proot-meta-file\./) next
        d=FILENAME; sub(/\/[^\/]*$/, "", d); print d "/" n }' {} + 2>/dev/null
    find $H -mindepth 1 ! -name '.proot-meta-file.*' 2>/dev/null | while IFS= read -r f; do
      [ -e "${f%/*}/.proot-meta-file.${f##*/}" ] || echo "$f"; done
  } | while IFS= read -r f; do
    if [ -L "$f" ]; then m=777; elif [ -d "$f" ]; then m=700; elif [ -f "$f" ] && [ -x "$f" ]; then m=700; elif [ -e "$f" ]; then m=600; else continue; fi
    meta_rec "$f" $m $ID
  done
}

repair() {
  N=$1; U=codex$N; H=/home/$U; ID=$((10000 + N))
  [ -d $H ] || { echo MC_ROOT_OK; return 0; }
  mkdir -p $H/.codex $H/work $H/.tmp
  if [ "$N" = 1 ] && [ -d /root/.codex ]; then # leftovers of the root-era login (never auth.json)
    for f in /root/.codex/* /root/.codex/.[!.]*; do
      [ -e "$f" ] || continue; b=${f##*/}
      [ "$b" = auth.json ] && continue
      [ -e "$H/.codex/$b" ] || mv "$f" "$H/.codex/$b"
    done
  fi
  stamp_home
  chown -R $ID:$ID $H
  chmod 700 $H $H/.codex
  find $H/.codex $H/.tmp -type d ! -name '.proot-meta-file.*' -exec chmod 700 {} +
  # private, but never strip an execute bit: Full keeps runnable binaries in CODEX_HOME
  # (packages/app-server-daemon/current/bin/codex, spawned as the detached app-server)
  find $H/.codex -type f ! -name '.proot-meta-file.*' -exec chmod u+rw,go-rwx {} +
  exec_packages
  echo MC_ROOT_OK
}

# Everything under CODEX_HOME/packages (Codex's own installed packages: bin/, codex-path/, codex-resources/) is 0700:
# runnable by its account only. Heals homes where an older repair set them 0600 (Full: "Permission denied").
exec_packages() {
  [ -d $H/.codex/packages ] || return 0
  find $H/.codex/packages -type f ! -name '.proot-meta-file.*' -exec chmod 700 {} +
}

# Code mode: newer models run every tool call through `codex-code-mode-host`, which codex looks up next to its own
# binary (install-context/src/lib.rs code_mode_host_program: <dir of current_exe>/codex-code-mode-host). Pinned to the
# release of the installed codex when it is the known one, sha256-checked against the release digest.
HOST=/usr/local/bin/codex-code-mode-host
HOST_V=0.174.0
HOST_SHA=3aa036ef5704bd69b6a879a2cd660269fb34419423773fbbe0fe491109b25198
install_host() {
  if [ -x $HOST ] && [ -s $HOST ] && $HOST --help >/dev/null 2>&1; then chmod 755 $HOST; echo "host present"; return 0; fi
  cur=$(/usr/local/bin/codex --version 2>/dev/null | awk '{print $NF}')
  d=$(mktemp -d /tmp/mc-host.XXXXXX) || return 1
  if [ "$cur" = "$HOST_V" ]; then
    url=https://github.com/openai/codex/releases/download/rust-v$HOST_V/codex-code-mode-host-aarch64-unknown-linux-musl.tar.gz
  else
    url=https://github.com/openai/codex/releases/download/rust-v$cur/codex-code-mode-host-aarch64-unknown-linux-musl.tar.gz
  fi
  ok=0
  if wget -q -O "$d/h.tgz" "$url"; then
    if [ "$cur" = "$HOST_V" ] && [ "$(sha256sum "$d/h.tgz" | awk '{print $1}')" != "$HOST_SHA" ]; then
      echo "code-mode host checksum mismatch"
    elif tar xzf "$d/h.tgz" -C "$d" && [ -f "$d/codex-code-mode-host-aarch64-unknown-linux-musl" ]; then
      chmod 755 "$d/codex-code-mode-host-aarch64-unknown-linux-musl" && mv -f "$d/codex-code-mode-host-aarch64-unknown-linux-musl" $HOST && ok=1
    else
      echo "code-mode host archive unexpected"
    fi
  else
    echo "code-mode host download failed"
  fi
  rm -f "$d/h.tgz" "$d/codex-code-mode-host-aarch64-unknown-linux-musl"; rmdir "$d" 2>/dev/null
  [ $ok = 1 ] && chown 0:0 $HOST 2>/dev/null; [ $ok = 1 ] && chmod 755 $HOST && echo "host installed ($cur)"
  [ $ok = 1 ]
}

# Bun (APIPlan's runtime): the official linux-aarch64-musl build, pinned + sha256-checked, plus the libstdc++/libgcc
# it links. Verified in CI (bun-smoke.yml: Alpine 3.25 aarch64 + USERLAND proot, as codexN). Idempotent; best effort.
BUN=/usr/local/bin/bun
BUN_V=1.3.4
BUN_SHA=c3dac29912b144789a2a4ee2108e595e6527f0f6c1b0f6e803bb319dc742e1de
install_bun() {
  if [ -x $BUN ] && [ "$($BUN --version 2>/dev/null)" = "$BUN_V" ]; then echo "bun present ($BUN_V)"; return 0; fi
  if [ ! -e /usr/lib/libstdc++.so.6 ] || [ ! -e /usr/lib/libgcc_s.so.1 ]; then
    apk add -q libstdc++ libgcc >/dev/null 2>&1 || { apk update -q >/dev/null 2>&1 && apk add -q libstdc++ libgcc >/dev/null 2>&1; } \
      || { echo "bun: libstdc++/libgcc install failed"; return 1; }
  fi
  d=$(mktemp -d /tmp/mc-bun.XXXXXX) || return 1; ok=0
  if wget -q -O "$d/b.zip" "https://github.com/oven-sh/bun/releases/download/bun-v$BUN_V/bun-linux-aarch64-musl.zip"; then
    if [ "$(sha256sum "$d/b.zip" | awk '{print $1}')" != "$BUN_SHA" ]; then echo "bun checksum mismatch"
    elif unzip -q -o "$d/b.zip" -d "$d" && [ -f "$d/bun-linux-aarch64-musl/bun" ]; then
      chmod 755 "$d/bun-linux-aarch64-musl/bun" && mv -f "$d/bun-linux-aarch64-musl/bun" $BUN.new && mv -f $BUN.new $BUN && ok=1
    else echo "bun archive unexpected"; fi
  else echo "bun download failed"; fi
  rm -f "$d/b.zip"; rmdir "$d/bun-linux-aarch64-musl" 2>/dev/null; rmdir "$d" 2>/dev/null
  [ $ok = 1 ] && { chown 0:0 $BUN 2>/dev/null; chmod 755 $BUN; meta_rec $BUN 755 0; $BUN --version >/dev/null 2>&1 && echo "bun installed ($BUN_V)"; }
  [ $ok = 1 ] && $BUN --version >/dev/null 2>&1
}

# APIPlan (Tami ACE693D9): the exact reviewed source export (tree 4ba734f3), shipped inside the APK and copied next to
# this script by the app. Root unpacks it read-only into /opt/apiplan (files 444, dirs 555, owner root, in proot's
# ownership records too) and refuses any other bytes. Each account then installs its OWN commands (~/.local/bin) and
# state (~/.apiplan) from it, as its own user (`migrate.sh user 12`). No login is read or changed; Ollama/Kimi unset.
APIPLAN=/opt/apiplan
APIPLAN_TAR=/usr/local/lib/mobilecodex/apiplan-source.tar
APIPLAN_SHA=20988ca69403d0135e532ce25781e1a62b86720c1a25b57dadec1fd9beef78c4
unlock_rm() { [ -e "$1" ] || return 0; chmod -R u+w "$1" 2>/dev/null; rm -rf "$1"; rm -f "${1%/*}/.proot-meta-file.${1##*/}"; }
install_apiplan() {
  if [ "$(cat $APIPLAN.sha 2>/dev/null)" = "$APIPLAN_SHA" ] && [ -f $APIPLAN/install.sh ]; then echo "apiplan present"; return 0; fi
  install_bun >/dev/null || { echo "apiplan: bun not installed"; return 1; }
  [ -s $APIPLAN_TAR ] || { echo "apiplan: source missing from the app"; return 1; }
  [ "$(sha256sum $APIPLAN_TAR | awk '{print $1}')" = "$APIPLAN_SHA" ] || { echo "apiplan: source checksum mismatch, refused"; return 1; }
  # only plain files and directories, relative paths, no "..", no Git metadata
  tar tvf $APIPLAN_TAR | awk '{t=substr($1,1,1); if (t!="-" && t!="d") bad=1} END{exit bad}' \
    || { echo "apiplan: archive has special members, refused"; return 1; }
  if tar tf $APIPLAN_TAR | grep -qE '^/|(^|/)\.\.(/|$)|(^|/)\.git(/|$)'; then echo "apiplan: archive paths refused"; return 1; fi
  N=$APIPLAN.new; O=$APIPLAN.old
  unlock_rm $N; mkdir -p $N; mkdir -p /opt; meta_rec /opt 755 0
  tar xf $APIPLAN_TAR -C $N || { unlock_rm $N; echo "apiplan: unpack failed"; return 1; }
  # ownership records first (they live inside the directories that become read-only), then the modes
  find $N -mindepth 1 ! -name '.proot-meta-file.*' | while IFS= read -r f; do
    if [ -d "$f" ]; then meta_rec "$f" 555 0; else meta_rec "$f" 444 0; fi; done
  find $N -type f ! -name '.proot-meta-file.*' -exec chmod 444 {} +
  find $N -mindepth 1 -type d -exec chmod 555 {} +
  unlock_rm $O; [ -d $APIPLAN ] && mv $APIPLAN $O
  mv $N $APIPLAN || { echo "apiplan: activate failed"; return 1; }
  rm -f /opt/.proot-meta-file.apiplan.new; meta_rec $APIPLAN 555 0; chmod 555 $APIPLAN
  unlock_rm $O
  rm -f $APIPLAN.sha; echo "$APIPLAN_SHA" > $APIPLAN.sha; meta_rec $APIPLAN.sha 444 0; chmod 444 $APIPLAN.sha
  echo "apiplan unpacked (${APIPLAN_SHA%"${APIPLAN_SHA#????????}"})"
}

# Open in the app: the guest has no browser. /usr/local/bin/mc-open (shipped next to this script, also written by the
# app on every launch) is xdg-open, sensible-browser, x-www-browser, www-browser and $BROWSER: it drops a request into
# $HOME/.mc-open/<ns>.req, which the app opens in its in-app browser (only files inside that account's own home).
install_open() {
  SRC=/usr/local/lib/mobilecodex/mc-open; B=/usr/local/bin
  mkdir -p $B
  if [ -s $SRC ] && ! cmp -s $SRC $B/mc-open; then cp -f $SRC $B/mc-open.new && mv -f $B/mc-open.new $B/mc-open; fi
  [ -s $B/mc-open ] || { echo "mc-open shim missing"; return 1; }
  chown 0:0 $B/mc-open 2>/dev/null; chmod 755 $B/mc-open; meta_rec $B/mc-open 755 0
  for l in xdg-open sensible-browser x-www-browser www-browser; do
    [ "$(readlink $B/$l 2>/dev/null)" = mc-open ] || { rm -f $B/$l; ln -s mc-open $B/$l; }
  done
  for N in "$@"; do
    case "$N" in ''|*[!0-9]*) continue ;; esac; U=codex$N; H=/home/$U; ID=$((10000 + N))
    [ -d $H ] || continue
    mkdir -p $H/.mc-open && chown $ID:$ID $H/.mc-open 2>/dev/null; chmod 700 $H/.mc-open; meta_rec $H/.mc-open 700 $ID
  done
}

# Open phone apps: /usr/local/bin/mc-app (mc-app open whatsapp / mc-app list) + a managed block in each account's
# $CODEX_HOME/AGENTS.md telling Codex it can. The block sits between markers; the user's own text is never touched.
install_apps() {
  SRC=/usr/local/lib/mobilecodex; B=/usr/local/bin
  mkdir -p $B
  if [ -s $SRC/mc-app ] && ! cmp -s $SRC/mc-app $B/mc-app; then cp -f $SRC/mc-app $B/mc-app.new && mv -f $B/mc-app.new $B/mc-app; fi
  [ -s $B/mc-app ] || { echo "mc-app missing"; return 1; }
  chown 0:0 $B/mc-app 2>/dev/null; chmod 755 $B/mc-app; meta_rec $B/mc-app 755 0
  [ -s $SRC/agents-phone.md ] || { echo "agents-phone.md missing"; return 1; }
  for N in "$@"; do
    case "$N" in ''|*[!0-9]*) continue ;; esac; U=codex$N; H=/home/$U; ID=$((10000 + N))
    [ -d $H/.codex ] || continue
    A=$H/.codex/AGENTS.md
    if [ -f $A ]; then
      awk '/<!-- mobile-codex:phone BEGIN/{skip=1} !skip{print} /<!-- mobile-codex:phone END -->/{skip=0}' $A \
        | awk 'NF{for(;b>0;b--)print "";print;next}{b++}' > $A.new  # drop the block + trailing blank lines
    else : > $A.new; fi
    { cat $A.new; [ -s $A.new ] && echo; cat $SRC/agents-phone.md; } > $A.tmp && mv -f $A.tmp $A; rm -f $A.new
    chown $ID:$ID $A 2>/dev/null; chmod 600 $A; meta_rec $A 600 $ID
  done
}

top_key() { # top_key <file> <key> <value>: add a top-level TOML key if missing (before any table)
  grep -qs "^$2[ =]" "$1" || { { echo "$2 = $3"; cat "$1"; } > "$1.new" && mv "$1.new" "$1"; }
}

case "$cmd" in
latest) echo $LATEST ;;
create) ensure_user "$1"; finish_user ;;
adopt-root)
  ensure_user 1
  if [ -d /root/.codex ]; then
    for f in /root/.codex/* /root/.codex/.[!.]*; do
      [ -e "$f" ] || continue; b=${f##*/}; rm -rf "$H/.codex/$b"; mv "$f" "$H/.codex/$b"
    done
    rmdir /root/.codex 2>/dev/null || true
  fi
  if [ -d /root/work ]; then
    for f in /root/work/* /root/work/.[!.]*; do
      [ -e "$f" ] || continue; b=${f##*/}; [ -e "$H/work/$b" ] || mv "$f" "$H/work/$b"
    done
  fi
  finish_user ;;
repair) repair "$1" ;;
host) install_host && echo MC_HOST_OK ;;
open) install_open "$@" && echo MC_OPEN_OK ;;
root)
  n=$1; shift
  case "$n" in
  1) # DNS + hosts
     printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\noptions single-request\n' > /etc/resolv.conf
     printf '127.0.0.1 localhost\n::1 localhost\n' > /etc/hosts
     echo MC_STEP_OK ;;
  2) # CA certificates (codex uses rustls with native roots via SSL_CERT_FILE)
     [ -s /etc/ssl/certs/ca-certificates.crt ] || apk add --no-cache ca-certificates >/dev/null 2>&1
     [ -s /etc/ssl/certs/ca-certificates.crt ] && echo MC_STEP_OK || echo "no CA bundle"
     ;;
  3) # tmux config (tmux itself is installed by the background tmux stage)
     printf '%s\n' 'set -g exit-empty off' 'set -g status off' 'set -g history-limit 20000' \
       'set -g default-terminal xterm-256color' 'set -g escape-time 10' 'set -g remain-on-exit on' \
       'set -g window-size manual' > /etc/mc-tmux.conf
     chmod 644 /etc/mc-tmux.conf; chmod 1777 /tmp
     [ -x /usr/bin/tmux ] && chmod 755 /usr/bin/tmux
     echo MC_STEP_OK ;;
  6) # Linux users for every account + ownership repair
     ok=1
     for N in "$@"; do
       ensure_user "$N"; finish_user | grep -q MC_OK || ok=0
       repair "$N" | grep -q MC_ROOT_OK || ok=0
     done
     [ $ok = 1 ] && echo MC_STEP_OK || echo "user setup failed" ;;
  4) # codex binary: refresh only when the latest release differs from the installed one.
     # Best effort: offline / rate-limited / failed download keeps the working binary and the chain goes on
     # (a blocking step 4 used to stop every later migration at schema 3 on phones without GitHub API access).
     cur=$(/usr/local/bin/codex --version 2>/dev/null | awk '{print $NF}')
     tag=$(wget -qO- https://api.github.com/repos/openai/codex/releases/latest 2>/dev/null \
           | sed -n 's/.*"tag_name": *"rust-v\([^"]*\)".*/\1/p' | head -1)
     if [ -z "$tag" ]; then echo "could not check the latest Codex version (offline?); keeping codex $cur"
     elif [ "$cur" != "$tag" ]; then
       ( cd /tmp && rm -f c.tgz codex-aarch64-unknown-linux-musl \
         && wget -q -O c.tgz https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz \
         && tar xzf c.tgz && chmod 755 codex-aarch64-unknown-linux-musl && mv -f codex-aarch64-unknown-linux-musl /usr/local/bin/codex ) \
         || echo "Codex download failed; keeping codex $cur"
       rm -f /tmp/c.tgz /tmp/codex-aarch64-unknown-linux-musl
     fi
     echo "codex $(/usr/local/bin/codex --version 2>/dev/null)"
     echo MC_STEP_OK ;;
  8) # code-mode host (every tool call of code-mode models fails closed without it); best effort, retried by
     # every later launch through `migrate.sh host` (Migrations.java) while it is missing
     install_host || echo "code-mode host not installed yet (will retry)"
     for N in "$@"; do ensure_user "$N" >/dev/null 2>&1; repair "$N" >/dev/null 2>&1; done
     echo MC_STEP_OK ;;
  9) # Full: restore the execute bit an older repair stripped from CODEX_HOME/packages of EVERY account home
     for d in /home/codex*; do [ -d "$d" ] || continue; N=${d#/home/codex}; case "$N" in ''|*[!0-9]*) continue ;; esac
       H=$d; exec_packages; done
     echo MC_STEP_OK ;;
  10) # open in the app: xdg-open/sensible-browser/x-www-browser/www-browser shim + every account's outbox
     install_open "$@" && echo MC_STEP_OK || echo "open shim not installed" ;;
  11) # open phone apps: mc-app + the AGENTS.md block that tells Codex it can (also refreshed by `migrate.sh apps`)
     install_open "$@" >/dev/null 2>&1; install_apps "$@" && echo MC_STEP_OK || echo "mc-app not installed" ;;
  12) # APIPlan source (best effort: offline phones retry on every launch through `migrate.sh apiplan`, Migrations.java)
     install_apiplan || echo "APIPlan not installed yet (will retry)"
     echo MC_STEP_OK ;;
  5|7) # account steps run as each user; make sure the users exist and own their homes first
     for N in "$@"; do ensure_user "$N" >/dev/null 2>&1; repair "$N" >/dev/null 2>&1; done
     echo MC_STEP_OK ;;
  all) # ownership repair of EVERY account home (/home/codex*), not only the listed ones
     for d in /home/codex*; do [ -d "$d" ] || continue; N=${d#/home/codex}; case "$N" in ''|*[!0-9]*) continue ;; esac; repair "$N" >/dev/null 2>&1; done
     echo MC_STEP_OK ;;
  *) echo "unknown step $n" ;;
  esac ;;
user)
  n=$1
  H="${CODEX_HOME:-$HOME/.codex}"; W="$HOME/work"
  case "$n" in
  7) # CODEX_HOME dirs Codex creates lazily (sessions/YYYY/MM/DD, tmp/arg0-linux, log)
     mkdir -p "$H/sessions" "$H/tmp" "$H/log" "$W" && touch "$H/sessions/.mc-probe" && rm -f "$H/sessions/.mc-probe" \
       && echo MC_STEP_OK || echo "CODEX_HOME not writable" ;;
  5) # config.toml keys, merged (never overwritten)
     mkdir -p "$H" "$W"; C="$H/config.toml"; touch "$C"
     top_key "$C" sandbox_mode '"danger-full-access"'
     top_key "$C" approval_policy '"never"'
     grep -qsF "[projects.\"$W\"]" "$C" || printf '\n[projects."%s"]\ntrust_level = "trusted"\n' "$W" >> "$C"
     echo MC_STEP_OK ;;
  8) # code mode back on: drop the `code_mode_host = false` that schema 5 used to write (the host is installed now)
     C="$H/config.toml"
     if grep -qs '^code_mode_host *= *false' "$C"; then sed -i '/^code_mode_host *= *false/d' "$C"; fi
     echo MC_STEP_OK ;;
  12) # this account's own APIPlan commands + state, from the read-only /opt/apiplan (best effort, retried by the app)
     want=$(cat /opt/apiplan.sha 2>/dev/null)
     if [ -z "$want" ] || [ ! -f /opt/apiplan/install.sh ]; then echo "apiplan not unpacked yet (will retry)"
     else
       mkdir -p "$HOME/.apiplan"; L="$HOME/.apiplan/.mc-install.log"
       if ( unset APIPLAN_OLLAMA APIPLAN_KIMI_HOME KIMI_CODE_HOME APIPLAN_KIMI_AUTH APIPLAN_KIMI_POOL_DIR \
              APIPLAN_ASSUME_YES APIPLAN_REPO APIPLAN_SRC
            export APIPLAN_HOME="$HOME/.apiplan" APIPLAN_BIN="$HOME/.local/bin" APIPLAN_CODEX_AUTH="$H/auth.json" \
              APIPLAN_NO_BUN=1 BUN_RUNTIME_TRANSPILER_CACHE_PATH=0 SHELL=/bin/sh NO_COLOR=1 PATH="$PATH:$HOME/.local/bin"
            cd /tmp && sh /opt/apiplan/install.sh </dev/null ) > "$L" 2>&1 && [ -f "$HOME/.local/bin/apiplan" ]; then
         echo "$want" > "$HOME/.apiplan/.mc-source-sha"; echo "apiplan installed for $(id -un)"
       else
         echo "apiplan install failed for $(id -un): $(tail -1 "$L")"
       fi
     fi
     echo MC_STEP_OK ;;
  *) echo MC_STEP_OK ;;
  esac ;;
apps) install_apps "$@" && echo MC_APPS_OK ;;
bun) install_bun && echo MC_BUN_OK ;;
apiplan) install_apiplan && echo MC_APIPLAN_OK ;;
*) echo "usage: migrate.sh latest|root|user|create|adopt-root|repair" ;;
esac
