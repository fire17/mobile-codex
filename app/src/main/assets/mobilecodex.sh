# Mobile Codex shell environment (root, or an account's own Linux user codex<N>)
export HOME="${HOME:-/root}"
export BROWSER=/usr/local/bin/xdg-open
export TERM=xterm-256color
export COLORTERM=truecolor
export LANG=C.UTF-8
cd "$HOME" 2>/dev/null
# an account's files are private to it
[ "$(id -u 2>/dev/null)" = 0 ] || umask 077

if [ ! -x /usr/local/bin/codex ]; then
  echo "Installing newest Codex…"
  if wget -O /tmp/c.tgz https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz \
     && tar xzf /tmp/c.tgz -C /tmp \
     && mv /tmp/codex-aarch64-unknown-linux-musl /usr/local/bin/codex; then
    chmod 755 /usr/local/bin/codex
  else
    echo "Codex download failed. Type 'exit' and reopen the app to retry."
  fi
  rm -f /tmp/c.tgz
fi

# landlock/seccomp sandboxing does not work under proot.
CH="${CODEX_HOME:-$HOME/.codex}"
mkdir -p "$CH"
if ! grep -qs '^sandbox_mode' "$CH/config.toml"; then
  { echo 'sandbox_mode = "danger-full-access"'; cat "$CH/config.toml" 2>/dev/null; } > "$CH/config.toml.new" \
    && mv "$CH/config.toml.new" "$CH/config.toml"
fi

echo "You are $(id -un 2>/dev/null || echo root) (CODEX_HOME=$CH). Type 'codex' to start."
echo "Sign in: 'codex login --device-auth' (or tap LOGIN)."
