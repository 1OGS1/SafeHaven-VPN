#!/usr/bin/env bash
set -euo pipefail

if [[ $(id -u) != 0 ]]; then
    printf '%s\n' 'Run this installer as root.' >&2
    exit 1
fi
if [[ $(uname -m) != x86_64 ]]; then
    printf '%s\n' 'This bundle requires Linux x86_64.' >&2
    exit 1
fi

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
sha256sum --check node.sha256

version=node-v24.22.3-linux-x64
staging=$(mktemp -d)
trap 'rm -rf -- "$staging"' EXIT
tar -xJf "$version.tar.xz" -C "$staging" "$version/bin/node" "$version/LICENSE"
[[ $("$staging/$version/bin/node" --version) == v24.22.3 ]]

install -d -m 0755 /opt/myvpn
install -m 0755 "$staging/$version/bin/node" /opt/myvpn/node
install -m 0644 "$staging/$version/LICENSE" /opt/myvpn/NODE-LICENSE
install -m 0644 server/main.mjs server/panel.mjs server/quota.mjs /opt/myvpn/
install -m 0644 myvpn.service /etc/systemd/system/myvpn.service

if [[ ! -e /etc/myvpn.env ]]; then
    umask 077
    secret=$(openssl rand -hex 32)
    sed -e 's|^DB_PATH=.*|DB_PATH=/var/lib/myvpn/accounts.sqlite|' \
        -e "s|^AUTH_SECRET=.*|AUTH_SECRET=$secret|" server/.env.example > /etc/myvpn.env
fi

systemctl daemon-reload
printf '%s\n' 'My VPN files installed in /opt/myvpn. Configuration: /etc/myvpn.env. Service is awaiting configuration.'

