# Epi

Epi runs a project's workflows in containers that are destroyed when the work is done.

It has two parts:

- **The tool** creates containers, runs the steps in them, brings the results back and destroys them. It lives in this repository.
- **The project wrapper** is two files that each project keeps in its own repository: `.epi/epi.yaml` says what to run, and `.devcontainer/devcontainer.json` says in which image.

Containers run in Docker on your computer for now. Running them on AWS comes later, with the same project files.

## Try it

You need Docker 28 or newer, Java 21, Maven, Go 1.25 or newer, and git.

```sh
mvn -f backend/pom.xml package -DskipTests
bin/epi-server                                           # "bin/epi-server stop" stops it
bin/epi run examples/hello greet --input name=Ada --on local
```

The kept files are in `epi-results/<run id>/`.

| Command | What it does |
| --- | --- |
| `epi run <folder> <workflow>` | Runs a workflow. `--input name=value`, `--out <folder>` and `--detach` are optional |
| `epi list` | Shows the newest runs |
| `epi logs <run> [-f]` | Shows a run's log |
| `epi results <run>` | Downloads the files that a run kept |
| `epi audit <run>` | Shows what a run was granted and what it tried to reach |
| `epi approve <folder>` | Approves what a project wants to reach |
| `epi destroy <run>` | Stops a run and destroys its container |
| `epi validate <folder>` | Checks a project's files without running anything |

## A project's files

```yaml
# .epi/epi.yaml
version: 1
resources: { cpu: 1, memory: 256mb, max_duration: 5m }
workflows:
  greet:
    inputs: [name]                  # steps read it as $EPI_INPUT_NAME
    steps:
      - run: ./greet.sh "$EPI_INPUT_NAME"
    keep: { files: [report/] }      # everything else is lost with the container
requests:                           # what the project wants to reach. Leave it out for no network at all
  ai: true                          # the Anthropic API, paid with your key
  network: [registry.npmjs.org]
  secrets:
    - { name: STRIPE_TEST_KEY, host: api.stripe.com }
```

`.devcontainer/devcontainer.json` needs an `image`. The [schema](backend/schema/src/main/resources/dev/epi/schema/epi-v1.schema.json) lists every setting. Agent steps, hooks, idle pausing and keeping a branch are already part of the format, but the tool refuses them until they are built.

## Network and secrets

`epi run` shows you a project's requests and asks for your approval. If they change later, it asks again.

- **Hosts.** A container reaches approved hosts through a proxy, on ports 80 and 443. Everything else fails, and `epi audit` shows the attempt.
- **Secrets.** Put real values in `~/.epi/secrets`, one `NAME=value` on each line. The container gets a placeholder in the variable `NAME`. The proxy puts the real value into request headers for the host you approved, and nowhere else.
- **AI.** Put `ANTHROPIC_API_KEY` in the same file. Programs that follow `ANTHROPIC_BASE_URL`, such as Claude Code, work without seeing the key.

Programs must follow the usual `HTTPS_PROXY` variable. A host that you approve can receive anything the container can read, so approve only hosts that you trust with the project.

## What to expect

- A container has no access to your files and no root user. Files that git ignores are not copied into it.
- Stopping the CLI with Ctrl-C stops the run. If the CLI is killed, the run finishes by itself.
- If the backend is killed, it destroys what was left behind as soon as it is running again. The container also stops by itself at its maximum duration.
- Docker containers share your computer's kernel, so don't use the local way for code that you believe is hostile.

## The code

| Folder | What it is |
| --- | --- |
| `agent/` | The small Go program inside each container that runs the steps |
| `backend/schema/` | Reads and checks the project's files |
| `backend/runner/` | The runner interface and its Docker version, with tests that every future runner must pass |
| `backend/control-plane/` | The backend: API, run states, logs and cleanup |
| `backend/cli/` | The `epi` command |
| `gateway/` | The outbound proxy and the AI route |
| `infra/local/` | What `bin/epi-server` starts |
| `tests/hostile/` | A project that tries to get out, run on every change |

Run the tests with `go test ./...` in `agent/`, `mvn verify` in `backend/`, and then `tests/end-to-end.sh`.
