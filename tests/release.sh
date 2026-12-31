#!/bin/bash
# Unpacks what tools/release.sh made and uses it the way a person does, without Maven, Go or Node.
# Needs Docker, Java, git and curl.
#
# usage: release.sh dist/epi-VERSION.tar.gz
set -euo pipefail
archive=$(realpath "$1")
work=$(mktemp -d)
export EPI_NAME=epi-release EPI_PORT=7630 EPI_URL=http://127.0.0.1:7630 EPI_HOME=$work/home EPI_TOKEN_FILE=$work/home/token
epi=$work/$(basename "$archive" .tar.gz)

finish() {
  status=$?
  [ $status = 0 ] || docker compose -f "$epi/infra/local/compose.yaml" logs --tail 40 || true
  docker compose -f "$epi/infra/local/compose.yaml" down -v >/dev/null 2>&1 || true
  rm -rf "$work"
  exit $status
}
trap finish EXIT
fail() { echo "FAILED: $1" >&2; exit 1; }

(cd "$(dirname "$archive")" && sha256sum -c --quiet "$(basename "$archive").sha256") || fail "the checksum"
tar -xzf "$archive" -C "$work"
for tool in mvn go node npm; do # these must not be needed
  mkdir -p "$work/without"
  printf '#!/bin/sh\necho "%s was used" >&2\nexit 1\n' "$tool" >"$work/without/$tool"
  chmod +x "$work/without/$tool"
done
export PATH=$work/without:$PATH
[ "$("$epi/bin/epi" --version 2>/dev/null)" = "epi $(cat "$epi/VERSION")" ] || fail "it does not know its version"
"$epi/bin/epi-server" start
cp -r "$epi/examples/hello" "$work/hello"
git -C "$work/hello" init -q
"$epi/bin/epi" run "$work/hello" greet --input name=Ada --on local --out "$work/out" | grep "Hello, Ada" || fail "no greeting"
curl -sf "$EPI_URL/" | grep -q "<title>" || fail "the app is not in it"
"$epi/bin/epi-server" stop
echo "The release works"
