#!/usr/bin/env bash
# Exercise the generated updater against a disposable bind mount on a Linux Docker runner.
set -euo pipefail
work=$(mktemp -d)
project="admin-db-test-$$"
sed "s/--project-name barkfluff/--project-name $project/" "$1" > "$work/update-all.sh"
cd "$work"
trap 'docker compose -p "$project" down' EXIT
touch .env
cat > docker-compose.yml <<'YAML'
services:
  admin-panel:
    image: alpine:3.25
    user: "1654:1654"
    command: ["sleep", "120"]
    volumes:
      - ./admindata:/app/db
YAML
mkdir admindata
docker compose -p "$project" run --rm --user 0:0 admin-panel sh -ec '
    cd /app/db
    echo original > tokens.db
    chmod 600 tokens.db
    touch unrelated
'
if bash update-all.sh >preflight.log 2>&1; then
    echo "Unexpected success with root-owned tokens.db" >&2
    exit 1
fi
grep -F 'AdminPanel preflight failed' preflight.log
test -z "$(docker compose -p "$project" ps -q admin-panel)"
bash update-all.sh --repair-admin-db
docker compose -p "$project" exec -T admin-panel sh -ec '
    cd /app/db
    test "$(id -u)" = 1654
    test "$(cat tokens.db)" = original
    test -w tokens.db
    test "$(stat -c %u unrelated)" = 0
    touch tokens-log.db
'
