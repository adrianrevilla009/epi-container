#!/bin/sh
# Runs at every start. Clones what was added to projects.txt since, and fetches the rest.
set -eu
sh scripts/pre-init.sh
for folder in projects/*/; do
  [ -d "$folder/.git" ] || continue
  git -C "$folder" fetch -q --all || echo "Could not fetch $folder"
  # Put what a project needs here, or in a script of its own, for example:
  # [ -f "$folder/package-lock.json" ] && (cd "$folder" && npm ci)
done
