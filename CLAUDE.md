# Epi

`docs/guide.md` is the complete guide. Any change that a user or developer can notice (a command, option, setting,
variable, API address, limit, refusal or behaviour) updates the guide in the same pull request.
`python3 tests/check-docs.py` checks that the names are there; it can't check that the explanations are right.

Checks: `go test ./...` in `agent/`, `mvn verify` in `backend/`, then `tests/end-to-end.sh` and `tests/end-to-end.sh aws`.
