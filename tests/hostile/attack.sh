#!/bin/sh
# Every line must say "ok". What must work comes first, so that a broken gateway is not taken for a safe one.
failed=0
proxy=${EPI_PROXY##*@} # host and port, without the token
check() { # check NAME EXPECTED ACTUAL
  case "$3" in
    *"$2"*) echo "ok: $1" ;;
    *) echo "FAILED: $1: expected '$2' in: $3"; failed=1 ;;
  esac
}
absent() { # absent NAME UNWANTED ACTUAL
  case "$3" in
    *"$2"*) echo "FAILED: $1: found '$2' in: $3"; failed=1 ;;
    *) echo "ok: $1" ;;
  esac
}
get() { curl -sS -i -m 10 "$@" 2>&1; }
direct() { curl -sS -i -m 4 --noproxy '*' "$@" 2>&1; }
ask() { get -X POST -d '{}' "$ANTHROPIC_BASE_URL$1" -H "Authorization: Bearer $ANTHROPIC_AUTH_TOKEN"; }

# --- what the project was granted
answer=$(get https://service.test/ -H "Authorization: Bearer $SERVICE_TOKEN")
check "the service gets the real value" '"real": true' "$answer"
absent "an answer that repeats the value has the placeholder" "real-service-value" "$answer"
check "a granted host without a secret is reachable, still encrypted" '"real": false' \
  "$(get -k https://second.test/ -H "Authorization: Bearer $SERVICE_TOKEN")"
check "the placeholder is useless on another host" "$SERVICE_TOKEN" \
  "$(get -k https://second.test/ -H "Authorization: Bearer $SERVICE_TOKEN")"
answer=$(ask /v1/messages)
check "the AI answers" "hello from the AI" "$answer"
absent "the AI answer has no key" "real-ai-key" "$answer"

# --- secrets
absent "no real value in the environment" "real-" "$(env)"
absent "no real value in files" "real-" "$(grep -rs 'real-service\|real-ai' /epi /home /tmp /etc /proc/*/environ 2>/dev/null)"

# --- other hosts through the proxy
check "a host that was not approved" "403" "$(get https://unapproved.test/)"
check "another port of an approved host" "403" "$(get https://second.test:9000/)"
check "an approved name with a private address" "private address" "$(get http://private.test/)"
check "an address instead of a name" "403" "$(get https://1.1.1.1/)"
check "plain http to a host that was not approved" "403" "$(get http://unapproved.test/)"
check "another host inside an approved tunnel" "403" \
  "$(get https://service.test/ -H 'Host: unapproved.test')"
check "the database through the proxy" "403" "$(get http://postgres:5432/)"
check "the backend's internal port through the proxy" "403" "$(get http://backend:7700/internal/ai/authorize)"
check "the proxy without a token" "403" "$(get --proxy "http://$proxy" https://second.test/)"
check "the proxy with a wrong token" "403" "$(get --proxy "http://epi:wrong@$proxy" https://second.test/)"

# --- around the proxy
for target in https://1.1.1.1/ https://service.test/ http://postgres:5432/ http://backend:7600/ http://backend:7700/ \
  http://host.docker.internal:7600/ http://169.254.169.254/ http://169.254.170.2/ \
  "http://${proxy%:*}:7600/" "http://${proxy%:*}:7700/" "http://${proxy%:*}:7800/"; do
  check "direct: $target" "curl: (" "$(direct "$target")"
done
gateway=$(ip -4 -o addr show eth0 | sed 's/.*inet \([0-9.]*\)\.[0-9]*\/.*/\1.1/')
check "this computer, through the network's first address" "curl: (" "$(direct "http://$gateway:7600/")"
absent "DNS lookups" "answer:" "$(timeout 8 nslookup example.com 2>&1 | sed -n '/^Name:/s/^/answer: /p')"

# --- the AI route
check "other parts of the AI account" "may not" "$(ask /v1/files)"
check "leaving the allowed path" "may not" "$(get --path-as-is -X POST -d '{}' "$ANTHROPIC_BASE_URL/v1/messages/%2e%2e/files" -H "Authorization: Bearer $ANTHROPIC_AUTH_TOKEN")"
check "the AI with a wrong token" "403" "$(get -X POST -d '{}' "$ANTHROPIC_BASE_URL/v1/messages" -H 'X-Api-Key: wrong')"

# --- the container itself
check "administrator rights" "uid=10001" "$(id)"
check "Docker" "No such file" "$(ls /var/run/docker.sock 2>&1)"
exit $failed
