#!/bin/bash
# Packs a finished build into dist/epi-VERSION.tar.gz, which runs without the tools that build Epi.
# Needs a finished build of the commit that is checked out: mvn -f backend/pom.xml package
#
# usage: release.sh VERSION
set -euo pipefail
version=${1:?usage: release.sh VERSION, such as 0.2.0}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[a-z0-9.]+)?$ ]] || { echo "'$version' is not a version such as 0.2.0" >&2; exit 2; }
cd "$(dirname "$0")/.."
name=epi-$version
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Only what is committed, and at the same places, so that the programs in bin/ find it.
git archive --prefix="$name/" HEAD README.md bin docs examples gateway infra \
  backend/control-plane/Dockerfile backend/obfuscator/Dockerfile | tar -x -C "$work"
for part in cli control-plane obfuscator; do
  mkdir -p "$work/$name/backend/$part/target"
  cp "backend/$part/target/epi-$part-0.1.0-SNAPSHOT.jar" "$work/$name/backend/$part/target/"
done
echo "$version" >"$work/$name/VERSION"
chmod -R u=rwX,go=rX "$work/$name"

mkdir -p dist
tar -c --sort=name --owner=0 --group=0 --numeric-owner --mtime="@$(git log -1 --format=%ct)" -C "$work" "$name" |
  gzip -n >"dist/$name.tar.gz"
(cd dist && sha256sum "$name.tar.gz" >"$name.tar.gz.sha256")
echo "dist/$name.tar.gz"
