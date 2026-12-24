#!/bin/sh
# Runs on the server, started by GitHub Actions. Switches to an image that was already loaded.
# If the new version does not become healthy, the previous one is started again.
set -eu
cd "$(dirname "$0")"
new=$1
old=$(cat current-tag 2> /dev/null || true)

start() {
  SPYCHECK_TAG=$1 docker compose up -d --remove-orphans
  i=0
  while [ $i -lt 40 ]; do
    id=$(SPYCHECK_TAG=$1 docker compose ps -q server)
    if [ "$(docker inspect -f '{{.State.Health.Status}}' "$id" 2> /dev/null)" = healthy ]; then return 0; fi
    i=$((i + 1))
    sleep 3
  done
  SPYCHECK_TAG=$1 docker compose logs --tail 50 server
  return 1
}

if start "$new"; then
  echo "$new" > current-tag
  # Only this project's own old images are removed.
  docker image ls spycheck-server --format '{{.Tag}}' | grep -vxF -e "$new" -e "${old:-$new}" | while read -r tag; do docker image rm "spycheck-server:$tag" || true; done
  echo "Version $new is running."
else
  echo "Version $new did not become healthy."
  if [ -n "$old" ] && [ "$old" != "$new" ]; then
    start "$old" && echo "Went back to version $old."
  fi
  exit 1
fi
