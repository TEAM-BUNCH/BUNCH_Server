#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
test "$(hostname)" = bunch-db
install -d -m 0755 /opt/bunch-db-metrics
install -m 0644 collect.py /opt/bunch-db-metrics/
install -m 0644 bunch-db-collect.{service,timer} /etc/systemd/system/
systemd-analyze verify bunch-db-collect.service bunch-db-collect.timer
systemctl daemon-reload
systemctl start bunch-db-collect.service
systemctl enable --now bunch-db-collect.timer
