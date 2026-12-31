#!/bin/bash
# Uses the real programs the way a person does, with a project that tries to get out,
# and then kills them in the middle of a run.
# Needs Docker and a finished build (mvn -f backend/pom.xml package).
#
# usage: end-to-end.sh [local|aws]
# "aws" does the same with the programs as infra/aws/backend.yaml sets them up, and a stand-in for AWS itself.
# It needs Python with PyYAML too.
set -euo pipefail
where=${1:-local}
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
chmod 755 "$work"
export EPI_RUNNER=$where EPI_NAME=epi-e2e EPI_PORT=7610 EPI_URL=http://127.0.0.1:7610
export EPI_HOME=$work/home EPI_TOKEN_FILE=$work/home/token
export EPI_AI_URL=http://service:9000 EPI_PRIVATE_HOSTS="service.test second.test git.test"
export TEST_DIR=$work/test
# bin/epi-server uses the normal setup and the services that this test needs.
export COMPOSE_FILE=$root/infra/local/compose.yaml:$root/tests/services/compose.yaml
backend=epi-e2e-backend-1
if [ "$where" = aws ]; then
  export COMPOSE_FILE=$root/tests/services/compose.yaml:$TEST_DIR/task/task.json:$root/tests/aws/compose.yaml
fi
start() {
  if [ "$where" = aws ]; then docker compose up -d --build --wait; else "$root/bin/epi-server" start; fi
}

finish() {
  status=$?
  if [ $status != 0 ]; then docker compose logs --tail 40 2>&1 | cut -c1-400; fi
  docker compose down -v >/dev/null 2>&1 || true
  rm -rf "$work"
  exit $status
}
trap finish EXIT

fail() { echo "FAILED: $1" >&2; exit 1; }
step() { echo "== $1"; }
epi() {
  if [ "$1" = run ]; then set -- "$@" --on "$where"; fi
  "$root/bin/epi" "$@"
}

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
git -C "$TEST_DIR/demo" checkout -qb asks-more
sed -i 's/service.test/second.test/' "$TEST_DIR/demo/.epi/epi.yaml"
git -C "$TEST_DIR/demo" -c user.name=Test -c user.email=test@localhost commit -qam "Ask for another host"
git -C "$TEST_DIR/demo" checkout -q -
git -C "$TEST_DIR/demo" checkout -qb broken
sed -i 's/^version: 1/version: 1\nresources: { cpu: 99 }/; /^resources: { cpu: [0-8]/d' "$TEST_DIR/demo/.epi/epi.yaml"
echo '{' >"$TEST_DIR/demo/.mcp.json"
git -C "$TEST_DIR/demo" add -A
git -C "$TEST_DIR/demo" -c user.name=Test -c user.email=test@localhost commit -qm "Break it"
git -C "$TEST_DIR/demo" checkout -q -
# The configuration repository of examples/, with an image that is quicker to build and one project to download.
cp -r "$root/examples/config-repo" "$TEST_DIR/config"
rm "$TEST_DIR/config/.devcontainer/devcontainer.json"
cat >"$TEST_DIR/config/.devcontainer/devcontainer.json" <<'JSON'
{ "build": { "dockerfile": "Dockerfile" } }
JSON
# Only https: what a test computer's own proxy may not let through otherwise.
cat >"$TEST_DIR/config/.devcontainer/Dockerfile" <<'DOCKERFILE'
FROM mcr.microsoft.com/devcontainers/base:noble
COPY extra-ca.pem /usr/local/share/ca-certificates/extra.crt
RUN update-ca-certificates && sed -i 's|http://|https://|g' /etc/apt/sources.list.d/*.sources
DOCKERFILE
cp "${EXTRA_CA:-/dev/null}" "$TEST_DIR/config/.devcontainer/extra-ca.pem"
cat >"$TEST_DIR/config/.epi/epi.yaml" <<'YAML'
version: 1
resources: { cpu: 2, memory: 2gb, max_duration: 20m }
hooks:
  pre_init: sh scripts/pre-init.sh && echo once >>init.log
  pre_configure: sh scripts/pre-configure.sh && echo again >>configure.log
  pre_destroy: sh scripts/pre-destroy.sh >destroy.log
requests:
  network: [archive.ubuntu.com, security.ubuntu.com]
YAML
echo https://git.test/demo.git >>"$TEST_DIR/config/projects.txt"
git -C "$TEST_DIR/config" init -q
git -C "$TEST_DIR/config" add -A
git -C "$TEST_DIR/config" -c user.name=Test -c user.email=test@localhost commit -qm "A configuration repository"
chmod -R a+rX "$TEST_DIR/demo" "$TEST_DIR/config"
cd "$work"

step "one command starts everything"
mkdir "$EPI_HOME"
cat "$TEST_DIR/cert.pem" ${EXTRA_CA:+"$EXTRA_CA"} >"$EPI_HOME/extra-ca.pem"
if [ "$where" = aws ]; then
  mkdir "$TEST_DIR/task"
  python3 "$root/tests/aws/render.py" "$TEST_DIR/task"
  printf 'e2e%.0s' {1..20} >"$EPI_TOKEN_FILE" # as in render.py, which has the secrets below too
fi
start 2>&1 | tail -3
[ "$where" = aws ] || cat >>"$EPI_HOME/secrets" <<'TEXT'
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
case $where in
  local) proxy=${proxy/epi-proxy/epi-e2e-proxy} ;;
  aws) proxy=${proxy/10.77.200.10/task} ;;
esac
answer=$(docker run --rm --network epi-e2e_outside curlimages/curl:8.17.0 \
  -sS -i -m 10 --proxy "$proxy" -k https://second.test/ 2>&1 || true)
grep -q 403 <<<"$answer" || fail "it still works: $answer"

step "npm install works for approved hosts only"
epi approve npm >/dev/null
epi run npm install || fail "npm could not install from an approved host"

step "two projects made by others run their own tests, with only the project files added"
download() { # download URL SHA256
  curl -fsSL --retry 3 -o "$work/download" "$1"
  echo "$2  $work/download" | sha256sum -c --quiet || fail "$1 changed"
}
mkdir python
download https://files.pythonhosted.org/packages/9c/cb/8ac0172223afbccb63986cc25049b154ecfb5e85932587206f42317be31d/itsdangerous-2.2.0.tar.gz \
  e0050c0b7da1eea53ffaf149c0cfbb5c6e2e2b69c4bef22c81fa6eb73e5f6173
tar -xzf download -C python --strip-components=1
download https://proxy.golang.org/github.com/spf13/cobra/@v/v1.8.0.zip \
  ba12924bbf9b40c3dfaddee45fb971a43908eb73fe0ffbbf7fd9e659e285c99c
unzip -q download
mv github.com/spf13/cobra@v1.8.0 go
for project in python go; do
  cp -r "$root/tests/real/$project/." "$project"
  git -C "$project" init -q
  epi approve "$project" >/dev/null
  epi run "$project" test --out "$work/$project-out" >"$work/$project.log" 2>&1 || { tail -30 "$work/$project.log"; fail "$project"; }
done
grep -q 'errors="0" failures="0" .*tests="[1-9]' python-out/report/tests.xml || fail "pytest did not run"
[ "$(grep -c '"Action":"pass".*"Test":' go-out/report/tests.json)" -gt 100 ] || fail "go test did not run"

step "Claude Code works on a spec, and its changes come back as a branch"
epi approve ai >/dev/null
epi run ai feature || fail "the AI workflow failed"
branch=$(git -C ai branch --list 'epi/*' --format '%(refname:short)')
[ "$(git -C ai show "$branch:feature.txt")" = "made-by-the-ai for maria.lopez@acme-mail.com" ] || fail "the branch does not have the change"
[ ! -e ai/feature.txt ] || fail "the working folder was changed"
epi run ai feature 2>&1 | grep -q "RUN npm" && fail "the image was built again"

step "the AI provider never saw a planted value"
for _ in $(seq 20); do # the count arrives a moment after the answer
  curl -sf -H "Authorization: Bearer $(cat "$EPI_TOKEN_FILE")" "$EPI_URL/v1/metrics" >"$work/metrics"
  grep -q '^epi_ai_tokens_total{.*kind="output"}' "$work/metrics" && break
  sleep 1
done
grep -q '^epi_ai_tokens_total{.*kind="output"}' "$work/metrics" || fail "the gateway counted no tokens"
docker compose exec -T service cat /tmp/ai-requests >"$work/ai-requests"
for kind in EMAIL SECRET PHONE; do
  grep -q "EPI_${kind}_" "$work/ai-requests" || fail "no $kind was hidden, so this proves nothing"
done
if grep -q "maria.lopez\|real-service-value\|612 345 678" "$work/ai-requests"; then fail "a value got out"; fi
run=$(epi list 2>/dev/null | awk '$2 == "ai" { print $1; exit }')
epi audit "$run" | grep "HIDDEN" || fail "the audit log does not say that values were hidden"

step "a model of your own works with both AI programs, and nothing goes to the AI provider"
if epi run ai own-model >"$work/refused.log" 2>&1; then fail "it ran with an unknown model"; fi
grep -q "There is no model 'qwen'" "$work/refused.log" || fail "it does not say what is missing"
epi model add qwen qwen-test:1b --url http://service:9001 >/dev/null
epi model test qwen | grep -q "hello from the AI" || fail "the test of the model"
before=$(docker compose exec -T service cat /tmp/ai-requests | wc -l)
epi run ai own-model || fail "the workflow with the own model failed"
[ "$(docker compose exec -T service cat /tmp/ai-requests | wc -l)" = "$before" ] || fail "something went to the AI provider"
docker compose exec -T service cat /tmp/own-requests >"$work/own-requests"
grep -q "EPI_EMAIL_" "$work/own-requests" || fail "nothing was hidden"
if grep -q "maria.lopez" "$work/own-requests"; then fail "a value got out"; fi

step "Epi notices when one of its parts is gone, and when it is back"
retry 60 epi health || { epi health || true; fail "a part does not work"; }
docker compose pause obfuscator >/dev/null 2>&1
is_noticed() { { epi health || true; } | grep -q "^PROBLEM .*Hiding of secrets"; }
retry 60 is_noticed || { epi health || true; fail "it did not notice"; }
docker compose unpause obfuscator >/dev/null 2>&1
retry 60 epi health || { epi health || true; fail "it does not see that the part is back"; }
curl -sf -H "Authorization: Bearer $(cat "$EPI_TOKEN_FILE")" "$EPI_URL/v1/metrics" >"$work/metrics"
grep -q '^epi_part_up{part="obfuscator"} 1' "$work/metrics" || fail "the metrics do not say how the parts are"

step "Epi measured what went through its gateway"
curl -sf -H "Authorization: Bearer $(cat "$EPI_TOKEN_FILE")" "$EPI_URL/v1/traffic" >"$work/traffic"
python3 - "$work/traffic" <<'PYTHON' || fail "the measurements are not right: $(cut -c 1-3000 "$work/traffic")"
import json, sys
seen = json.load(open(sys.argv[1]))
ai, hosts = seen["ai"], {host["host"]: host for host in seen["hosts"]}
assert ai["answered"] > 0 and ai["hidden"] > 0
assert 0 < ai["first"]["p50"] <= ai["answer"]["p50"] and ai["epi"]["p95"] >= 0
assert {"qwen"} == {each["model"] for each in seen["models"] if each["own"]}
assert {"EMAIL", "SECRET", "PHONE"} <= {each["kind"] for each in seen["hidden"]}
assert hosts["unapproved.test"]["blocked"] > 0 and hosts["unapproved.test"]["opened"] == 0
assert seen["network"]["opened"] > 0 and seen["connectP95"] > 0
PYTHON
grep -q '^epi_ai_first_seconds_count [1-9]' "$work/metrics" || fail "Prometheus gets no times"

step "a budget raises an alert, and stops what costs money"
printf 'http://service:9001/hook' | epi secret set EPI_ALERT_WEBHOOK >/dev/null
epi budget test >/dev/null || fail "no test alert"
epi budget set 0.01 --stop
if epi run project greet --input name=Ada >"$work/refused.log" 2>&1; then fail "it ran without a budget"; fi
grep -q "budget of .0.01 is used up" "$work/refused.log" || fail "it does not say why"
has_alert() { docker compose exec -T service cat /tmp/alerts | grep -q "Epi: everything has used"; }
retry 60 has_alert || fail "the alert did not arrive"
epi budget list | grep -q "^everything .*stops" || fail "the budget is not listed"
epi budget remove
epi secret remove EPI_ALERT_WEBHOOK

step "a run waits for a person, also while the backend restarts"
status=0; epi run project review >"$work/cli.log" 2>&1 || status=$?
[ $status = 3 ] || fail "expected the code for waiting, got $status"
grep -q "The run is paused: Look at the note" "$work/cli.log" || fail "it does not say what it waits for"
run=$(sed -n 's/^Run //p' "$work/cli.log")
docker kill -s KILL "$backend" >/dev/null
start >/dev/null 2>&1
retry 20 is_gone "$run" || fail "the container is still there"
epi resume "$run" --project project | grep -q from-before || fail "the note got lost"

step "a whole run works in the app, without the CLI"
EPI_LOGIN=$(epi app 2>/dev/null) EPI_TOKEN=$(cat "$EPI_TOKEN_FILE") npm --prefix "$root/app" test -- --trace off || fail "the app"
branch=$(docker compose exec -T git git -C /tmp/git/demo.git branch --list 'epi/*' --format '%(refname:short)')
[ "$(docker compose exec -T git git -C /tmp/git/demo.git show "$branch:greeting.txt")" = $'Hello, Ada\nChecked' ] ||
  fail "the pushed branch is wrong"

step "an issue and a pull request start their workflow, and only for whoever belongs to the repository"
on_github() { docker compose exec -T git sh -c "cat >/tmp/$1"; }
echo '[{"number": 1, "title": "Old", "author_association": "OWNER"}]' | on_github issues
epi trigger save greet-issues https://git.test/you/demo.git greet --issues --input 'name={title}' --on "$where" --approve |
  grep -q "new from now on" || fail "the trigger was not saved"
cat <<'JSON' | on_github issues
[{"number": 3, "title": "$(id)", "author_association": "MEMBER"},
 {"number": 2, "title": "From a stranger", "author_association": "NONE", "user": {"login": "stranger"}},
 {"number": 1, "title": "Old", "author_association": "OWNER"}]
JSON
started() { epi trigger list 2>/dev/null | sed -n "s/^  .*  $1  run //p" | grep .; }
retry 100 started 3 || { epi trigger list; fail "nothing started"; }
epi trigger list | grep "  2  skipped: stranger does not belong" || fail "it does not say why"
if started 1; then fail "it started for an old issue"; fi
run=$(started 3)
retry 60 sh -c "'$root/bin/epi' logs $run | grep -qF 'Hello, \$(id)'" || fail "the title did not arrive"
epi destroy "$run"
commit=$(git -C "$TEST_DIR/demo" rev-parse asks-more)
epi trigger save check-pulls https://git.test/you/demo.git long --pull-requests --on "$where" >/dev/null
echo '[{"number": 4, "author_association": "OWNER", "head": {"sha": "'"$commit"'", "ref": "asks-more"}, "base": {"ref": "main"}}]' | on_github pulls
# Its commit asks for another host than what was approved.
refused() { epi trigger list 2>/dev/null | grep "4@${commit:0:10}  failed: .*need your approval"; }
retry 100 refused || { epi trigger list; fail "what the pull request asks for was not refused"; }
run=$(epi trigger start check-pulls --number 4 --approve 2>/dev/null) || fail "a person could not start it"
epi trigger list | grep -q "4@${commit:0:10}  run $run" || fail "the new run is not listed"
epi destroy "$run"
epi trigger pause check-pulls && epi trigger list | grep -q "check-pulls .*paused" || fail "it is not paused"
epi trigger delete check-pulls
epi trigger delete greet-issues

step "a configuration can be checked, and its machine tried out"
epi config check https://git.test/config.git >"$work/check.log" || { cat "$work/check.log"; fail "a good one"; }
grep -q "reach archive.ubuntu.com" "$work/check.log" || fail "it does not say what is asked for"
if epi config check https://git.test/demo.git --branch broken >"$work/check.log" 2>&1; then fail "a broken one passed"; fi
[ "$(grep -c "resources.cpu\|not valid JSON" "$work/check.log")" = 2 ] || { cat "$work/check.log"; fail "it does not say everything"; }
epi config check https://git.test/demo.git --on "$where" --build --approve >"$work/check.log" 2>&1 ||
  { cat "$work/check.log"; fail "the machine could not be made"; }

state() { epi workspace list 2>/dev/null | awk '$1 == "dev" { print $2 }'; }
is_state() { [ "$(state)" = "$1" ]; }
inside() { epi ssh dev "$1" 2>"$work/ssh.log" || { cat "$work/ssh.log" >&2; fail "ssh: $1"; }; }

step "a workspace is a machine to work in, over SSH"
epi skill-source add demo https://git.test/demo.git >"$work/source.log" || fail "the source was not added"
grep -q "^  demo:house-style$" "$work/source.log" || { cat "$work/source.log"; fail "its skill is not offered"; }
grep -q "left out: skills/asks-nobody: .*carried out on loading" "$work/source.log" || fail "it does not say what is left out"
epi config save demo-machine https://git.test/demo.git --on "$where" --idle 20s --root --skills grilling,find-bugs,demo:house-style >/dev/null
epi skills hard questions | grep "^  grilling " >/dev/null || fail "the skills are not listed"
epi workspace create dev --config demo-machine --no-root --idle 25m >/dev/null
if epi workspace edit dev --skills gone >/dev/null 2>&1; then fail "there is no such skill"; fi
epi workspace edit dev --idle 20s >/dev/null
[ "$(epi workspace list | awk '$1 == "dev" { print $3, $4 }')" = "$where 20s" ] || fail "the configuration was not used"
if epi workspace edit dev --tools java:8 >/dev/null 2>&1; then fail "there is no such version"; fi
epi tools | grep "^java:25, java:21" >/dev/null || fail "the tools are not listed"
epi config delete demo-machine
epi workspace start dev --approve >"$work/start.log" 2>&1 || { cat "$work/start.log"; fail "it did not start"; }
[ "$(inside 'pwd')" = /workspace ] || fail "not in the project"
inside 'git log --oneline | grep -q "A demo project"' # a real clone, with its history
inside 'echo kept >kept.txt'
skills=$(inside 'for each in $(echo "$CLAUDE_CODE_PLUGIN_DIRS" | tr : " "); do ls "$each/skills"; done')
[ "$skills" = $'house-style\ngrilling\nfind-bugs' ] || fail "expected the ticked skills, got: $skills"
if inside 'cat /epi/files/skills/demo/skills/house-style/SKILL.md' | grep allowed-tools; then fail "a skill gives itself permission"; fi
if epi skill-source remove demo >/dev/null 2>&1; then fail "it is still ticked"; fi

step "a source shows what is new in its skills, and copies it only when told to"
epi skill-source news demo | grep -q "are the newest" || fail "nothing changed yet"
docker compose exec -T git sh -ec 'git clone -q /tmp/git/demo.git /tmp/news && cd /tmp/news
  echo "Use no jargon." >>skills/house-style/SKILL.md
  git -c user.name=Test -c user.email=test@localhost commit -qam "Another rule" && git push -q'
epi skill-source news demo >"$work/news.log"
grep -q "^+Use no jargon.$" "$work/news.log" || { cat "$work/news.log"; fail "the difference is not shown"; }
epi skill-source list | grep -q "1 changed since then" || fail "the list does not say it"
if epi skill-source update demo --commit "$(printf '0%.0s' {1..40})" >/dev/null 2>&1; then fail "nobody has read that commit"; fi
epi skill-source update demo --commit "$(sed -n 's/.*--commit //p' "$work/news.log")" >/dev/null || fail "it was not taken over"
epi skill-source news demo | grep -q "are the newest" || fail "it is still new"

step "Epi knows how much of its machine the workspace uses"
curl_api() { curl -sf -H "Authorization: Bearer $(cat "$EPI_TOKEN_FILE")" "$EPI_URL$1"; }
is_measured() {
  curl_api /v1/workspaces/dev/usage | python3 -c '
import json, sys
now = json.load(sys.stdin)["now"]
assert now["cpu"] is not None and 0 < now["memoryBytes"] < now["memoryLimitBytes"] and 0 < now["diskBytes"] < now["diskTotalBytes"]
assert now["ownDisk"] == (sys.argv[1] == "aws")' "$where" 2>/dev/null
}
retry 60 is_measured || fail "not measured: $(curl_api /v1/workspaces/dev/usage | cut -c 1-500)"

step "an app that runs inside opens with a link, and only with one"
if epi preview dev 2>"$work/preview.log"; then fail "there is no app yet"; fi
grep -q "Nothing listens" "$work/preview.log" || fail "it does not say what is missing"
inside "printf '%s\n' 'while read -r line && [ \${#line} -gt 1 ]; do :; done' \
  'printf \"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nfrom the app\"' >/tmp/app
  nohup nc -lk -p 3000 -e sh /tmp/app >/dev/null 2>&1 &"
retry 20 epi preview dev || fail "the app was not found"
link=$(epi preview dev 2>/dev/null)
page=${link%%/.epi*}/
[ "$(curl -sL -c "$work/cookies" "$link")" = "from the app" ] || fail "the link does not open it"
[ "$(curl -s -b "$work/cookies" "$page")" = "from the app" ] || fail "it opens only once"
curl -s "$page" "$link" | grep "from the app" && fail "somebody else can open it"

step "a secret is entered in Epi, kept encrypted, and only its name comes back"
printf 'vault-secret-value' | epi secret set MCP_TOKEN --workspace dev >/dev/null
[ "$(epi secret list --workspace dev)" = MCP_TOKEN ] || fail "the secret is not listed"
docker compose exec -T database pg_dump -U epi epi >"$work/dump.sql" 2>/dev/null ||
  docker compose exec -T postgres pg_dump -U epi epi >"$work/dump.sql" || fail "no dump"
grep -q MCP_TOKEN "$work/dump.sql" || fail "it is not in the database"
grep -q vault-secret-value "$work/dump.sql" && fail "it is in the database as it is"

step "git works from inside, and the token stays outside"
token=$(inside 'echo $GIT_TOKEN_GIT_TEST')
[[ $token == epi-secret-* ]] || fail "expected a placeholder, got $token"
inside 'git config user.name Test && git config user.email test@localhost &&
  git checkout -qb from-workspace && git add kept.txt && git commit -qm "From a workspace" &&
  git push -q origin from-workspace'
[ "$(docker compose exec -T git git -C /tmp/git/demo.git show from-workspace:kept.txt)" = kept ] || fail "nothing was pushed"

step "an open SSH connection keeps a machine alive, and without one it stops by itself"
inside 'sleep 30'
is_state RUNNING || fail "it stopped while someone was connected"
retry 90 is_state STOPPED || fail "it did not stop"
run=$(epi list 2>/dev/null | awk '$2 == "dev" { print $1; exit }')
epi logs "$run" 2>&1 | grep "not in use" >/dev/null || fail "not for being idle"
is_gone "$run" || fail "the container is still there"

step "the project folder is there again on the next start, also after the backend was killed"
[ "$(inside 'cat kept.txt; git branch --show-current')" = $'kept\nfrom-workspace' ] || fail "the work got lost" # ssh starts it
inside 'echo more >more.txt'
run=$(epi list 2>/dev/null | awk '$2 == "dev" { print $1; exit }')
docker kill -s KILL "$backend" >/dev/null
start >/dev/null 2>&1
retry 30 is_gone "$run" || fail "the container is still there"
epi workspace start dev >/dev/null 2>&1 || fail "it did not start again"
[ "$(inside 'cat more.txt')" = more ] || fail "what was not saved yet got lost"
epi workspace stop dev 2>/dev/null || fail "it did not stop"
epi workspace delete dev

step "a configuration repository downloads its projects, with root and Docker where they were asked for"
# The stand-in for AWS can't run Docker inside.
rootful=$([ "$where" = local ] && echo --root || true)
epi workspace create dev https://git.test/config.git --on "$where" $rootful --tools github >/dev/null
if epi workspace start dev --approve >"$work/start.log" 2>&1; then fail "it started without the tool's secret"; fi
grep -q "GH_TOKEN is missing" "$work/start.log" || { cat "$work/start.log"; fail "it does not say what is missing"; }
printf 'gh-secret-value' | epi secret set GH_TOKEN >/dev/null
epi workspace start dev --approve >"$work/start.log" 2>&1 || { cat "$work/start.log"; fail "it did not start"; }
[ "$(inside 'git -C projects/demo log --format=%s | tail -1')" = "A demo project" ] || fail "the project was not cloned"
# Epi installed it, from a host that only the tick allows.
inside 'gh --version && case $GH_TOKEN in epi-secret-*) ;; *) exit 1 ;; esac' | grep -q "^gh version" || fail "the tool is not there"
if [ -n "$rootful" ]; then
  [ "$(inside 'sudo id -u')" = 0 ] || fail "no root"
  # An image made of the machine's own files, so that nothing has to be pulled.
  inside 'tar -ch /bin/true $(ldd /bin/true | grep -o "/[^ )]*") 2>/dev/null | docker import - own >/dev/null &&
    docker run --rm --network host own /bin/true && docker compose version >/dev/null && docker buildx version >/dev/null'
else
  inside '! sudo -n true 2>/dev/null' || fail "root without asking"
fi
epi workspace stop dev 2>/dev/null || fail "it did not stop"
retry 90 is_state STOPPED || fail "it did not stop"
hooks=$(inside 'cat init.log configure.log; test -f destroy.log && echo destroyed')
[ "$hooks" = $'once\nagain\nagain\ndestroyed' ] || fail "the hooks did not run as they should: $hooks"
epi workspace stop dev 2>/dev/null || fail "it did not stop"
epi workspace delete dev

step "a new workspace starts from a prebuilt project folder, but never from one for an older commit"
epi config save ready https://git.test/config.git --on "$where" --prebuild --approve >/dev/null || fail "it was not saved"
is_prebuilt() { [ "$(epi config list 2>/dev/null | awk '$1 == "ready" { print $6 }')" = ready ]; }
retry 180 is_prebuilt || { epi config list; fail "it was not prebuilt"; }
first_start() { # what the log of a new workspace has, once its hooks were carried out
  epi workspace create dev --config ready >/dev/null
  epi workspace start dev --approve >"$work/start.log" 2>&1 || { cat "$work/start.log"; fail "it did not start"; }
  hooks=$(inside 'cat init.log configure.log; test -d projects/demo/.git && echo cloned')
  epi logs "$(epi list 2>/dev/null | awk '$2 == "dev" { print $1; exit }')" >"$work/first.log" 2>&1
  epi workspace stop dev 2>/dev/null || fail "it did not stop"
  epi workspace delete dev
}
first_start
grep "was prebuilt from the newest commit" "$work/first.log" || fail "the prebuilt folder was not used"
[ "$hooks" = $'once\nagain\nagain\ncloned' ] || fail "the first hook was not carried out ahead of time: $hooks"
docker compose exec -T git sh -c 'cd /tmp/git/config.git && git -c user.name=Test -c user.email=test@localhost \
  commit-tree -p HEAD -m "Another commit" "HEAD^{tree}" | xargs git update-ref HEAD'
first_start
grep "No prebuilt project folder is ready" "$work/first.log" || { head -20 "$work/first.log"; fail "it does not say that nothing was ready"; }
[ "$hooks" = $'once\nagain\ncloned' ] || fail "it did not start the normal way: $hooks"
epi config delete ready

step "stopping the CLI stops the run"
# A script's background programs ignore Ctrl-C, so this sends TERM, which the CLI handles the same way.
"$root/bin/epi" run project slow --on "$where" >"$work/cli.log" 2>&1 & # not the function, so that $! is the CLI
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
kill -TERM $! || fail "no CLI to stop"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 5 is_gone "$run" || fail "the container is still there"

step "a killed CLI leaves no container behind"
"$root/bin/epi" run project slow --on "$where" >"$work/cli.log" 2>&1 & # not the function, so that $! is the CLI
retry 20 grep -q working "$work/cli.log" || fail "the run did not start"
kill -KILL $! || fail "no CLI to kill"
run=$(sed -n 's/^Run //p' "$work/cli.log")
retry 20 is_gone "$run" || fail "the container is still there"
epi list | grep "$run" | grep -q SUCCEEDED || fail "the run did not finish"

step "a killed backend leaves nothing behind once it is back"
run=$(epi run hostile slow --detach 2>/dev/null)
retry 20 is_running "$run" || fail "the run did not start"
docker kill -s KILL "$backend" >/dev/null
! is_gone "$run" || fail "expected the container to survive the kill"
start >/dev/null 2>&1
retry 20 is_gone "$run" || fail "the container is still there"
epi list | grep "$run" | grep -q "DESTROYED *FAILED" || fail "the run was not closed"

step "a second backend on the same database refuses to start"
docker compose run --rm --no-deps backend >"$work/second.log" 2>&1 && fail "it started"
grep -q "Another Epi backend" "$work/second.log" || fail "wrong reason"

step "no secret is in a log"
if docker compose logs 2>&1 | grep -n "real-ai-key\|real-service-value\|real-git-token\|vault-secret-value\|$(cat "$EPI_TOKEN_FILE")"; then fail "there is one"; fi

if [ "$where" = aws ]; then
  step "the backend did only what its role allows"
  if docker compose logs aws | grep "NOT ALLOWED"; then fail "it needs more than infra/aws gives it"; fi
fi

echo "All good."
