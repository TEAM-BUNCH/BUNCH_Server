#!/usr/bin/env bash
# Runs on the CI runner after successful publication, never on pull requests.
set -euo pipefail

: "${APP_IMAGE:?}" "${SSH_HOST:?}" "${SSH_USER:?}" "${SSH_PRIVATE_KEY:?}" "${SSH_KNOWN_HOSTS:?}"
: "${SSH_PORT:?}" "${GITHUB_TOKEN:?}" "${GITHUB_ACTOR:?}" "${GITHUB_SHA:?}"
: "${GITHUB_RUN_ID:?}" "${GITHUB_RUN_ATTEMPT:?}" "${GITHUB_REF_NAME:?}"

[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]] || exit 1
[[ "$GITHUB_RUN_ID" =~ ^[0-9]+$ && "$GITHUB_RUN_ATTEMPT" =~ ^[0-9]+$ ]] || exit 1
[[ "$GITHUB_ACTOR" =~ ^[a-zA-Z0-9][a-zA-Z0-9-]*(\[bot\])?$ ]] || exit 1
[[ "$APP_IMAGE" == "ghcr.io/team-bunch/bunch_server:$GITHUB_SHA" ]] || exit 1
[[ "$SSH_USER" =~ ^[a-zA-Z0-9_][a-zA-Z0-9._-]*$ ]] || { echo 'Invalid SSH_USER.' >&2; exit 1; }
[[ "$SSH_HOST" =~ ^[a-zA-Z0-9][a-zA-Z0-9.-]*$ ]] || { echo 'Invalid SSH_HOST.' >&2; exit 1; }
[[ "$SSH_PORT" =~ ^[0-9]+$ ]] && (( 10#$SSH_PORT >= 1 && 10#$SSH_PORT <= 65535 )) || {
  echo 'Invalid SSH_PORT.' >&2
  exit 1
}
[[ -n "${SSH_PRIVATE_KEY//[[:space:]]/}" ]] || { echo 'SSH_PRIVATE_KEY is empty.' >&2; exit 1; }
[[ -n "${SSH_KNOWN_HOSTS//[[:space:]]/}" ]] || { echo 'SSH_KNOWN_HOSTS is empty.' >&2; exit 1; }
case "$GITHUB_REF_NAME" in
  dev) deploy_role=dev ;;
  main) deploy_role=prod ;;
  *) echo 'Only dev and main pushes may deploy.' >&2; exit 1 ;;
esac

work_dir=$(mktemp -d)
chmod 0700 "$work_dir"
trap 'rm -rf -- "$work_dir"' EXIT

key_file="$work_dir/deploy_key"
known_hosts_file="$work_dir/known_hosts"
(
  umask 077
  printf '%s\n' "$SSH_PRIVATE_KEY" > "$key_file"
  printf '%s\n' "$SSH_KNOWN_HOSTS" > "$known_hosts_file"
)

archive="$work_dir/deploy.tar.gz"
# Tracked deployment assets only: no environment file, local state or credentials.
git archive --format=tar.gz "$GITHUB_SHA" \
  deploy/blue-green/deploy.py deploy/blue-green/compose.yaml \
  deploy/blue-green/monitoring.compose.yaml deploy/blue-green/nginx/nginx.conf \
  deploy/monitoring/config.alloy deploy/monitoring/prometheus.yaml > "$archive"

ssh_opts=(
  -i "$key_file"
  -o IdentitiesOnly=yes
  -o BatchMode=yes
  -o PasswordAuthentication=no
  -o KbdInteractiveAuthentication=no
  -o StrictHostKeyChecking=yes
  -o "UserKnownHostsFile=$known_hosts_file"
  -o ConnectTimeout=15
  -o ServerAliveInterval=15
  -o ServerAliveCountMax=3
)

remote_archive=".bunch-blue-green-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}.tar.gz"
scp "${ssh_opts[@]}" -P "$SSH_PORT" "$archive" "$SSH_USER@$SSH_HOST:$remote_archive"

printf '%s' "$GITHUB_TOKEN" |
  ssh "${ssh_opts[@]}" -p "$SSH_PORT" "$SSH_USER@$SSH_HOST" "
    set -eu
    archive=\"\$HOME/$remote_archive\"
    export DOCKER_CONFIG=\$(mktemp -d)
    trap 'rm -rf -- \"\$DOCKER_CONFIG\"; rm -f -- \"\$archive\"' EXIT
    deploy_dir=\"\$HOME/$deploy_role\"
    # Initialization and the Tunnel switch remain deliberate one-time operations.
    test -f \"\$deploy_dir/compose.yaml\"
    test -f \"\$deploy_dir/.env\"
    test -f \"\$deploy_dir/.blue-green/active.conf\" || {
      echo 'Blue-green setup is missing in ~/$deploy_role; complete the initial setup first.' >&2
      exit 1
    }
    test -f \"\$deploy_dir/.blue-green/tunnel-ready\" || {
      echo 'API Tunnel routing is not confirmed; verify nginx routing before enabling CI deployment.' >&2
      exit 1
    }
    release=\"\$HOME/bunch-deploy/releases/$GITHUB_SHA\"
    mkdir -p \"\$release\"
    tar -xzf \"\$archive\" -C \"\$release\"
    docker login ghcr.io -u '$GITHUB_ACTOR' --password-stdin
    docker pull '$APP_IMAGE'
    python3 \"\$release/deploy/blue-green/deploy.py\" deploy --sha '$GITHUB_SHA' --directory \"\$deploy_dir\"
  "
