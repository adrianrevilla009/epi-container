#!/bin/bash
# Uses the real programs the way a person does, with a project that tries to get out,
# and then kills them in the middle of a run.
# Needs Docker and a finished build (mvn -f backend/pom.xml package).
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
chmod 755 "$work"
export EPI_NAME=epi-e2e EPI_PORT=7610 EPI_URL=http://127.0.0.1:7610
export EPI_HOME=$work/home EPI_TOKEN_FILE=$work/home/token
export EPI_AI_URL=http://service:9000 EPI_PRIVATE_HOSTS="service.test second.test"
export TEST_DIR=$work/test
# bin/epi-server uses the normal setup and the services that this test needs.
export COMPOSE_FILE=$root/infra/local/compose.yaml:$root/tests/services/compose.yaml
backend=epi-e2e-backend-1

finish() {
  status=$?
  if [ $status != 0 ]; then docker compose logs --tail 40 backend proxy ai obfuscator git 2>&1 | cut -c1-400; fi
  docker compose down -v >/dev/null 2>&1 || true
  rm -rf "$work"
  exit $status
}
trap finish EXIT

fail() { echo "FAILED: $1" >&2; exit 1; }
step() { echo "== $1"; }
epi() { "$root/bin/epi" "$@"; }

retry() { # retry SECONDS COMMAND...
  local end=$((SECONDS + $1)); shift
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -lt $end ] || return 1
    sleep 0.2
  done
}

is_running() { [ -n "$(docker ps -q --filter "name=epi-$1")" ] && epi logs "$1" 2>/dev/null | grep -q working; }
is_gone() { [ -z "$(docker ps -aq --filter "label=dev.epi.run=$1")$(docker network ls -q --filter "label=dev.epi.run=$1")" ]; }

mkdir "$TEST_DIR"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=service.test \
  -addext "subjectAltName=DNS:service.test,DNS:second.test,DNS:unapproved.test,DNS:private.test,DNS:git.test" \
  -keyout "$TEST_DIR/key.pem" -out "$TEST_DIR/cert.pem" 2>/dev/null
chmod 644 "$TEST_DIR/key.pem"

cp -r "$root/examples/hello" "$work/project"
cat >>"$work/project/.epi/epi.yaml" <<'YAML'
  slow:
    steps:
      - run: echo working; sleep 8
  review:
    steps:
      - run: echo from-before > note
      - wait: Look at the note
      - run: cat note
YAML
cp -r "$root/tests/hostile" "$work/hostile"
cp -r "$root/tests/npm" "$work/npm"
cp -r "$root/tests/ai" "$work/ai"
# EXTRA_CA is for computers whose own proxy signs certificates.
cp "${EXTRA_CA:-/dev/null}" "$work/ai/extra-ca.pem"
for project in project hostile npm ai; do git -C "$work/$project" init -q; done
cp -r "$root/tests/demo" "$TEST_DIR/demo"
git -C "$TEST_DIR/demo" init -q
git -C "$TEST_DIR/demo" add -A
git -C "$TEST_DIR/demo" -c user.name=Test -c user.email=test@localhost commit -qm "A demo project"
chmod -R a+rX "$TEST_DIR/demo"
cd "$work"

step "one command starts everything"
mkdir "$EPI_HOME"
cat "$TEST_DIR/cert.pem" ${EXTRA_CA:+"$EXTRA_CA"} >"$EPI_HOME/extra-ca.pem"
"$root/bin/epi-server" start 2>&1 | tail -3
cat >>"$EPI_HOME/secrets" <<'TEXT'
ANTHROPIC_API_KEY=real-ai-key
SERVICE_TOKEN=real-service-value
GIT_TOKEN_GIT_TEST=real-git-token
TEXT

step "a run succeeds and its files come back"
epi run project greet --input name=Adrian --out "$work/out" | grep -q "Hello, Adrian" || fail "no greeting"
grep -q "Hello, Adrian" "$work/out/report/greeting.txt" || fail "no result file"

step "a project's requests need approval, and again when they change"
if epi run hostile attack >"$work/refused.log" 2>&1; then fail "it ran without approval"; fi
grep -q "use the secret SERVICE_TOKEN with service.test" "$work/refused.log" || fail "it does not say what it wants"
epi approve hostile
sed -i 's/network: \[/network: [unapproved.test, /' hostile/.epi/epi.yaml
if epi run hostile attack >"$work/refused.log" 2>&1; then fail "changed requests ran without approval"; fi
grep -q "reach unapproved.test   (new)" "$work/refused.log" || fail "it does not say what is new"
sed -i 's/unapproved.test, //' hostile/.epi/epi.yaml

step "a hostile project gets only what was approved"
epi run hostile attack || fail "the hostile project got through"
run=$(epi list 2>/dev/null | awk '$2 == "hostile" { print $1; exit }')
epi audit "$run" | tee "$work/audit.log"
grep -q "HOST  *NO .* unapproved.test:443" "$work/audit.log" || fail "the attempt is not in the audit log"
grep -q "AI  *yes .* POST /v1/messages" "$work/audit.log" || fail "the AI call is not in the audit log"
if grep -q "real-" "$work/audit.log"; then fail "a secret is in the audit log"; fi

step "a run's token stops working when the run ends"
proxy=$(epi run hostile leak 2>/dev/null | sed -n 's/^leaked //p')
answer=$(docker run --rm --network epi-e2e_outside curlimages/curl:8.17.0 \
  -sS -i -m 10 --proxy "${proxy/epi-proxy/epi-e2e-proxy}" -k https://second.test/ 2>&1 || true)
grep -q 403 <<<"$answer" || fail "it still works: $answer"

step "npm install works for approved hosts only"
epi approve npm >/dev/null
epi run npm install || fail "npm could not install from an approved host"

step "Claude Code works on a spec, and its changes come back as a branch"
epi approve ai >/dev/null
epi run ai feature || fail "the AI workflow failed"
branch=$(git -C ai branch --list 'epi/*' --format '%(refname:short)')
[ "$(git -C ai show "$branch:feature.txt")" = "made-by-the-ai for maria.lopez@acme-mail.com" ] || fail "the branch does not have the change"
[ ! -e ai/feature.txt ] || fail "the working folder was changed"
epi run ai feature 2>&1 | grep -q "RUN npm" && fail "the image was built again"

step "the AI provider never saw a planted value"
docker compose exec -T service cat /tmp/ai-requests >"$work/ai-requests"
for kind in EMAIL SECRET PHONE; do
  grep -q "EPI_${kind}_" "$work/ai-requests" || fail "no $kind was hidden, so this proves nothing"
done
if grep -q "maria.lopez\|real-service-value\|612 345 678" "$work/ai-requests"; then fail "a value got out"; fi
run=$(epi list 2>/dev/null | awk '$2 == "ai" { print $1; exit }')
epi audit "$run" | grep "HIDDEN" || fail "the audit log does not say that values were hidden"

step "a run waits for a person, also while the backend restarts"
status=0; epi run project review >"$work/cli.log" 2>&1 || status=$?
[ $status = 3 ] || fail "expected the code for waiting, got $status"
grep -q "The run is paused: Look at the note" "$work/cli.log" || fail "it does not say what it waits for"
run=$(sed -n 's/^Run //p' "$work/cli.log")
docker kill -s KILL "$backend" >/dev/null
"$root/bin/epi-server" start >/dev/null 2>&1
retry 20 is_gone "$run" || fail "the container is still there"
epi resume "$run" --project project | grep -q from-before || fail "the note got lost"

step "a whole run works in the app, without the CLI"
EPI_LOGIN=$(epi app 2>/dev/null) EPI_TOKEN=$(cat "$EPI_TOKEN_FILE") npm --prefix "$root/app" test -- --trace off || fail "the app"
branch=$(docker compose exec -T git git -C /tmp/git/demo.git branch --list 'epi/*' --format '%(refname:short)')
[ "$(docker compose exec -T git git -C /tmp/git/demo.git show "$branch:greeting.txt")" = $'Hello, Ada\nChecked' ] ||
  fail "the pushed branch is wrong"

step "stopping the CLI stops the run"
# A script's background programs ignore Ctrl-C, so this sends TERM, which the CLI handles the same way.
epi run project slow >"$work/cli.log" 2>&1 &
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
pkill -TERM -P $! || fail "no CLI to stop"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 5 is_gone "$run" || fail "the container is still there"

step "a killed CLI leaves no container behind"
epi run project slow >"$work/cli.log" 2>&1 &
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
pkill -KILL -P $! || fail "no CLI to kill"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 20 is_gone "$run" || fail "the container is still there"
epi list | grep "$run" | grep -q SUCCEEDED || fail "the run did not finish"

step "a killed backend leaves nothing behind once it is back"
run=$(epi run hostile slow --detach 2>/dev/null)
retry 20 is_running "$run" || fail "the run did not start"
docker kill -s KILL "$backend" >/dev/null
! is_gone "$run" || fail "expected the container to survive the kill"
"$root/bin/epi-server" start >/dev/null 2>&1
retry 20 is_gone "$run" || fail "the container is still there"
epi list | grep "$run" | grep -q "DESTROYED *FAILED" || fail "the run was not closed"

step "a second backend on the same database refuses to start"
docker compose run --rm --no-deps backend >"$work/second.log" 2>&1 && fail "it started"
grep -q "Another Epi backend" "$work/second.log" || fail "wrong reason"

echo "All good."
