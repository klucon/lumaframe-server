#!/usr/bin/env bash
# Temporary development PostgreSQL for Lumaframe Server (data in RAM only, gone after stopping).
#   eval "$(tools/dev-db.sh start)"   # starts the database and sets LUMAFRAME_(TEST_)DATABASE_URL
#   tools/dev-db.sh url [dev|test]    # prints the database URL for a manual run or for tests
#   tools/dev-db.sh stop
# Docker picks the port (always free); a fixed port can be forced with LUMAFRAME_DEV_DB_PORT.
set -euo pipefail
NAME=lumaframe-server-dev-db
# Two separate databases: lumaframe_dev for a manually started server, lumaframe_test for automated tests,
# which drop the schema in every test. A shared database would wipe the data of the manual run.
url() {
  local port
  port=$(docker port "$NAME" 5432/tcp | head -1 | sed 's/.*://')
  echo "postgresql://lumaframe:lumaframe@127.0.0.1:${port}/lumaframe_${1:-dev}"
}
case "${1:-start}" in
  start)
    if ! docker ps --format '{{.Names}}' | grep -qx "$NAME"; then
      # After stopping, a --rm container takes a moment to be removed.
      for _ in $(seq 30); do docker ps -a --format '{{.Names}}' | grep -qx "$NAME" || break; sleep 1; done
      docker run -d --rm --name "$NAME" -p "127.0.0.1:${LUMAFRAME_DEV_DB_PORT:-}:5432" --tmpfs /var/lib/postgresql:rw \
        --label cz.klucon.lumaframe.dev-db=1 \
        -e POSTGRES_USER=lumaframe -e POSTGRES_PASSWORD=lumaframe -e POSTGRES_DB=lumaframe_dev postgres:18 >/dev/null
      ok=
      for _ in $(seq 60); do docker exec "$NAME" pg_isready -U lumaframe -d lumaframe_dev -q 2>/dev/null && { ok=1; break; }; sleep 1; done
      [ -n "$ok" ] || { echo "PostgreSQL did not start" >&2; exit 1; }
      docker exec "$NAME" createdb -U lumaframe lumaframe_test
      # Automatic shutdown after 4 hours so a forgotten development database does not keep running
      # (for example during host backups). Stops only this container.
      cid=$(docker inspect -f '{{.Id}}' "$NAME")
      nohup setsid sh -c "sleep 14400; docker stop $cid" >/dev/null 2>&1 &
    fi
    echo "export LUMAFRAME_TEST_DATABASE_URL=$(url test)"
    echo "export LUMAFRAME_DATABASE_URL=$(url)"
    echo "PostgreSQL ready: $(url)" >&2 ;;
  url) url "${2:-dev}" ;;
  stop) docker stop "$NAME" >/dev/null && echo "zastaveno" >&2 ;;
  *) echo "usage: $0 start|url|stop" >&2; exit 2 ;;
esac
