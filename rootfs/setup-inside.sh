#!/bin/bash
# Runs inside an arm64 Debian container; produces the Mobile Codex userland.
set -euxo pipefail
export DEBIAN_FRONTEND=noninteractive
PKGS="$(grep -v '^#' /in/packages.txt | xargs)"
[ "${DROP_BUILD_ESSENTIAL:-0}" = 1 ] && PKGS="$(echo "$PKGS" | sed 's/build-essential//')"
apt-get update
apt-get install -y --no-install-recommends $PKGS

# newest Codex
curl -fsSL -o /tmp/c.tgz https://github.com/openai/codex/releases/latest/download/codex-aarch64-unknown-linux-musl.tar.gz
tar xzf /tmp/c.tgz -C /tmp
install -m 755 /tmp/codex-aarch64-unknown-linux-musl /usr/local/bin/codex
rm -f /tmp/c.tgz /tmp/codex-aarch64-unknown-linux-musl
/usr/local/bin/codex --version | tee /out/codex-version.txt

# config
mkdir -p /root/.codex /root/work /root/.config /root/.local/bin && chmod 700 /root && chmod 1777 /tmp
printf 'sandbox_mode = "danger-full-access"\n' > /root/.codex/config.toml
install -m 755 /in/mc-open /usr/local/bin/mc-open
ln -sf mc-open /usr/local/bin/xdg-open
install -m 644 /in/profile.sh /etc/profile.d/mobilecodex.sh
echo 'for f in /etc/profile.d/*.sh; do [ -r "$f" ] && . "$f"; done' >> /root/.bashrc
echo 'mobile-codex' > /etc/hostname

# slim down
apt-get clean
rm -rf /var/lib/apt/lists/* /var/cache/apt/* /var/cache/debconf/*-old /var/log/* \
       /usr/share/doc/* /usr/share/man/* /usr/share/info/* /usr/share/lintian /root/.cache /root/.npm /tmp/*
find /usr/share/locale -mindepth 1 -maxdepth 1 ! -name 'C*' ! -name 'en' ! -name 'locale.alias' -exec rm -rf {} + || true
find / -xdev -name '__pycache__' -type d -prune -exec rm -rf {} + || true
dpkg -l | awk '/^ii/{print $2" "$3}' > /out/dpkg-list.txt
