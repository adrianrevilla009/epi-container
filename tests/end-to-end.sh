#!/bin/bash
# Uses the real programs the way a person does, and then kills them in the middle of a run.
# Needs Docker and a finished build (mvn -f backend/pom.xml package).
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
export EPI_TOKEN_FILE=$work/token EPI_URL=http://127.0.0.1:7610
export EPI_DB_URL=jdbc:postgresql://127.0.0.1:7611/epi
server_jar=("$root"/backend/control-plane/target/epi-control-plane-*.jar)
server=

finish() {
  status=$?
  [ -z "$server" ] || kill "$server" 2>/dev/null || true
  docker rm -f epi-e2e-postgres >/dev/null 2>&1 || true
  [ $status = 0 ] || tail -40 "$work"/server.log || true
  rm -rf "$work"
  exit $status
}
trap finish EXIT

fail() { echo "FAILED: $1" >&2; exit 1; }
step() { echo "== $1"; }

retry() { # retry SECONDS COMMAND...
  local end=$((SECONDS + $1)); shift
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -lt $end ] || return 1
    sleep 0.2
  done
}

start_server() {
  java -jar "${server_jar[0]}" --server.port=7610 --epi.cleanup-interval=2s >>"$work/server.log" 2>&1 &
  server=$!
  retry 60 "$root/bin/epi" list || fail "the backend did not start"
}

container() { docker ps -aq --filter "label=dev.epi.run=$1"; }
is_running() { [ -n "$(container "$1")" ] && "$root/bin/epi" logs "$1" | grep -q working; }
is_gone() { [ -z "$(container "$1")" ]; }

docker run -d --rm --name epi-e2e-postgres -e POSTGRES_USER=epi -e POSTGRES_PASSWORD=epi \
  -p 127.0.0.1:7611:5432 postgres:17-alpine >/dev/null
retry 30 docker exec epi-e2e-postgres pg_isready -h 127.0.0.1 -U epi || fail "Postgres did not start"

cp -r "$root/examples/hello" "$work/project"
cat >>"$work/project/.epi/epi.yaml" <<'YAML'
  slow:
    steps:
      - run: echo working; sleep 8
YAML
git -C "$work/project" init -q
cd "$work"
start_server

step "a run succeeds and its files come back"
"$root/bin/epi" run project greet --input name=Adrian --out "$work/out" | grep -q "Hello, Adrian" || fail "no greeting"
grep -q "Hello, Adrian" "$work/out/report/greeting.txt" || fail "no result file"

step "a container can't reach the network"
"$root/bin/epi" run project offline || fail "the network was reachable"

# A script's background programs ignore Ctrl-C, so this sends TERM, which the CLI handles the same way.
step "stopping the CLI stops the run"
"$root/bin/epi" run project slow >"$work/cli.log" 2>&1 &
cli=$!
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
kill -TERM "$cli"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 5 is_gone "$run" || fail "the container is still there"

step "a killed CLI leaves no container behind"
"$root/bin/epi" run project slow >"$work/cli.log" 2>&1 &
cli=$!
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
kill -KILL "$cli"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 20 is_gone "$run" || fail "the container is still there"
"$root/bin/epi" list | grep "$run" | grep -q SUCCEEDED || fail "the run did not finish"

step "a killed backend leaves no container behind once it is back"
run=$("$root/bin/epi" run project slow --detach)
retry 20 is_running "$run" || fail "the run did not start"
kill -KILL "$server"; wait "$server" 2>/dev/null || true
[ -n "$(container "$run")" ] || fail "expected the container to survive the kill"
start_server
retry 5 is_gone "$run" || fail "the container is still there"
"$root/bin/epi" list | grep "$run" | grep -q "DESTROYED *FAILED" || fail "the run was not closed"

step "a second backend on the same database refuses to start"
if java -jar "${server_jar[0]}" --server.port=7612 >"$work/second.log" 2>&1; then fail "it started"; fi
grep -q "Another Epi backend" "$work/second.log" || fail "wrong reason"

echo "All good."
