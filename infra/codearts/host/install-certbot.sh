#!/usr/bin/env bash
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get install -y python3-venv
if [ ! -x /opt/pj-certbot/bin/certbot ]; then
  python3 -m venv /opt/pj-certbot
  /opt/pj-certbot/bin/pip install --index-url https://pypi.org/simple 'certbot==5.11.0'
fi
/opt/pj-certbot/bin/certbot --version
install -d -m 0755 /var/lib/pj-acme/.well-known/acme-challenge
