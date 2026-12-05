# Mobile Codex login environment
export HOME=/root
export BROWSER=/usr/local/bin/mc-open
export TERM=xterm-256color
export COLORTERM=truecolor
export LANG=C.UTF-8
cd "$HOME" 2>/dev/null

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
mkdir -p "$HOME/.codex"
if ! grep -qs '^sandbox_mode' "$HOME/.codex/config.toml"; then
  { echo 'sandbox_mode = "danger-full-access"'; cat "$HOME/.codex/config.toml" 2>/dev/null; } > "$HOME/.codex/config.toml.new" \
    && mv "$HOME/.codex/config.toml.new" "$HOME/.codex/config.toml"
fi

echo "Type 'codex' to start."
echo "Sign in: 'codex login --device-auth' (or tap LOGIN)."
