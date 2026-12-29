#!/bin/sh
# Clones every project of projects.txt that is not there yet.
set -eu
mkdir -p projects
grep -v '^ *\(#\|$\)' projects.txt | while read -r url branch; do
  folder=projects/$(basename "$url" .git)
  [ -d "$folder" ] || git clone ${branch:+--branch "$branch"} "$url" "$folder" </dev/null
done
