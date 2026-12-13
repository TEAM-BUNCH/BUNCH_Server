#!/usr/bin/env bash
# Runs on the CI runner after successful publication, never on pull requests.
set -euo pipefail

: "${APP_IMAGE:?}" "${SSH_HOST:?}" "${SSH_USER:?}" "${SSH_PASSWORD:?}"
: "${SSH_PORT:?}" "${GITHUB_TOKEN:?}" "${GITHUB_ACTOR:?}" "${GITHUB_SHA:?}"
: "${GITHUB_RUN_ID:?}" "${GITHUB_RUN_ATTEMPT:?}" "${GITHUB_REF_NAME:?}"
[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]] || exit 1
[[ "$GITHUB_RUN_ID" =~ ^[0-9]+$ && "$GITHUB_RUN_ATTEMPT" =~ ^[0-9]+$ ]] || exit 1
[[ "$GITHUB_ACTOR" =~ ^[a-zA-Z0-9][a-zA-Z0-9-]*(\[bot\])?$ ]] || exit 1
[[ "$APP_IMAGE" == "ghcr.io/team-bunch/bunch_server:$GITHUB_SHA" ]] || exit 1
case "$GITHUB_REF_NAME" in
  dev) deploy_role=dev ;;
  main) deploy_role=prod ;;
  *) echo 'Only dev and main pushes may deploy.' >&2; exit 1 ;;
esac

archive=$(mktemp)
trap 'rm -f -- "$archive"' EXIT
# Tracked deployment assets only: no environment file, local state or credentials.
git archive --format=tar.gz "$GITHUB_SHA" \
  deploy/blue-green/deploy.py deploy/blue-green/compose.yaml \
  deploy/blue-green/monitoring.compose.yaml deploy/blue-green/nginx/nginx.conf \
  deploy/monitoring/config.alloy deploy/monitoring/prometheus.yaml > "$archive"
remote_archive=".bunch-blue-green-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}.tar.gz"
sshpass -d 3 scp -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 \
  -P "$SSH_PORT" "$archive" "$SSH_USER@$SSH_HOST:$remote_archive" 3<<< "$SSH_PASSWORD"

printf '%s' "$GITHUB_TOKEN" |
  sshpass -d 3 ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 \
    -p "$SSH_PORT" "$SSH_USER@$SSH_HOST" "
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
    " 3<<< "$SSH_PASSWORD"
