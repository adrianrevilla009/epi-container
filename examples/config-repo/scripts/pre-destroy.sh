#!/bin/sh
# The project folder is kept when the machine stops. This only says what was not pushed.
for folder in projects/*/; do
  [ -d "$folder/.git" ] || continue
  [ -z "$(git -C "$folder" status --porcelain)" ] || echo "$folder has changes that are not committed"
  [ -z "$(git -C "$folder" log --branches --not --remotes --oneline)" ] || echo "$folder has commits that are not pushed"
done
