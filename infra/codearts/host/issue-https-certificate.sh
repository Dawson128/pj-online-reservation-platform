#!/usr/bin/env bash
set -euo pipefail
umask 077
public_ip=${PJ_PUBLIC_IP:-139.9.101.3}
python3 - "$public_ip" <<'PY'
import ipaddress,sys
if ipaddress.ip_address(sys.argv[1]).version != 4: raise ValueError('IPv4 test target required')
PY
test -x /opt/pj-certbot/bin/certbot
install -d -m 0755 /var/lib/pj-acme/.well-known/acme-challenge
if [ ! -s /etc/letsencrypt/live/$public_ip/fullchain.pem ]; then
  if [ "${PJ_ACCEPT_ACME_TOS:-}" != yes ]; then
    echo 'Read the ACME provider agreement and set PJ_ACCEPT_ACME_TOS=yes before first issuance' >&2
    exit 2
  fi
  if ss -ltn '( sport = :80 )' | tail -n +2 | grep -q .; then
    echo 'Port 80 already occupied; review ACME routing before issuing certificate' >&2
    exit 2
  fi
  python3 -m http.server 80 --bind 0.0.0.0 --directory /var/lib/pj-acme > /var/log/pj-acme-bootstrap.log 2>&1 &
  helper_pid=$!
  trap 'kill "$helper_pid" 2>/dev/null || true; wait "$helper_pid" 2>/dev/null || true' EXIT
  /opt/pj-certbot/bin/certbot certonly --non-interactive --agree-tos \
    --register-unsafely-without-email --preferred-profile shortlived \
    --webroot --webroot-path /var/lib/pj-acme --ip-address $public_ip \
    --cert-name $public_ip --key-type ecdsa
fi
openssl x509 -in /etc/letsencrypt/live/$public_ip/fullchain.pem -noout -issuer -dates -ext subjectAltName
install -d -m 0755 /etc/letsencrypt/renewal-hooks/deploy
cat > /etc/letsencrypt/renewal-hooks/deploy/pj-nginx-reload <<'HOOK'
#!/bin/sh
set -eu
for container in $(docker ps -q --filter label=com.docker.compose.project=pj-test --filter label=com.docker.compose.service=web); do
  docker exec "$container" nginx -t
  docker exec "$container" nginx -s reload
done
HOOK
chmod 0755 /etc/letsencrypt/renewal-hooks/deploy/pj-nginx-reload
cat > /etc/systemd/system/pj-certbot-renew.service <<'UNIT'
[Unit]
Description=Renew PJ test IP certificate and reload HTTPS gateway
After=network-online.target docker.service
Wants=network-online.target
[Service]
Type=oneshot
ExecStart=/opt/pj-certbot/bin/certbot renew --non-interactive --quiet
UNIT
cat > /etc/systemd/system/pj-certbot-renew.timer <<'UNIT'
[Unit]
Description=Check short-lived IP certificate renewal twice daily
[Timer]
OnCalendar=*-*-* 00,12:00:00
RandomizedDelaySec=1800
Persistent=true
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now pj-certbot-renew.timer
systemctl list-timers --all pj-certbot-renew.timer --no-pager
