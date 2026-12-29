# Epi

Epi creates containers from a git repository, with the tools and the AI configuration that the repository describes. You work in them yourself (a **workspace**), or they run a list of steps on their own (a **run**) and are then destroyed.

It has two parts:

- **The tool** creates containers, runs the steps in them, brings the results back and destroys them. It lives in this repository.
- **The project wrapper** is two files that each project keeps in its own repository: `.epi/epi.yaml` says what to run, and `.devcontainer/devcontainer.json` says in which image.

Containers run in Docker on your computer, or on AWS with the same project files. **The AWS way has never run in a real account yet**, only against a stand-in that follows Amazon's documentation.

## Try it

You need Docker 28 or newer, Java 21, Maven, Go 1.26 or newer, Node.js 22.12 or newer, git and an SSH client.

```sh
mvn -f backend/pom.xml package -DskipTests
bin/epi-server                                           # "bin/epi-server stop" stops it
bin/epi run examples/hello greet --input name=Ada --on local
```

`bin/epi app` prints a link that opens the app in your browser. There you can start, watch, pause and destroy runs, approve what a project asks for, and see what each project costs.

The kept files are in `epi-results/<run id>/`.

| Command | What it does |
| --- | --- |
| `epi run <folder> <workflow>` | Runs a workflow. `--input name=value`, `--out <folder>` and `--detach` are optional |
| `epi app` | Prints a link that opens the app and logs you in |
| `epi list` | Shows the newest runs |
| `epi logs <run> [-f]` | Shows a run's log |
| `epi diff <run>` | Shows what a paused or finished run changed |
| `epi results <run>` | Downloads the files that a run kept |
| `epi audit <run>` | Shows what a run was granted and what it tried to reach |
| `epi approve <folder>` | Approves what a project wants to reach |
| `epi pause <run>` | Pauses a run after its current step |
| `epi resume <run>` | Continues a paused run |
| `epi destroy <run>` | Stops a run and destroys its container |
| `epi validate <folder>` | Checks a project's files without running anything |

## Workspaces

In the app, under **Workspaces**, save one: a name, a git address, a branch, where it runs, and after how many minutes without use it stops. **Start** reads the repository's newest commit, asks you to approve what it wants to reach, and boots a machine with it. **Open** gives you terminals in the browser. What runs in a terminal, such as an AI agent, goes on when you close the page. The same from a terminal:

```sh
bin/epi workspace create demo https://github.com/you/project --idle 30m
bin/epi workspace start demo
bin/epi shell demo --terminal agent1    # one of the same terminals as in the browser
bin/epi ssh demo                        # plain SSH; "-L 3000:localhost:3000" reaches a server inside
bin/epi workspace stop demo
```

**VS Code** (or another editor that connects over SSH): add the output of `bin/epi ssh-config demo` to `~/.ssh/config`, then connect to the host it names with the *Remote - SSH* extension. Connecting starts a stopped workspace. Set `remote.SSH.localServerDownload` to `always`, so VS Code's server is copied from your computer and not downloaded from inside. The image needs glibc and git, so not an Alpine image.

- **Idle** means that no SSH connection is open and nothing was typed or printed in a terminal for the time you set. A page that only shows a quiet terminal does not count.
- **What is kept** between starts is the project folder, `/workspace`, with its git history. Everything else is lost, also the home folder, so a login or shell history there is gone after a stop.
- **Changes to the configuration** in the repository apply at the next start. The project folder keeps your version of the files, so `git pull` there brings them up to date.
- **Git push** works from inside if you added a `GIT_TOKEN_…` secret (below). The container only sees a placeholder.
- A workspace stops by itself, and keeps its project folder, after 7 days at the latest, or after somewhat less than 8 hours on AWS, which ends every MicroVM then. Start it again to go on.

A workspace needs only `.devcontainer/devcontainer.json`. Add `.epi/epi.yaml` for `resources`, `requests` and `hooks`. Claude Code finds its own files (`CLAUDE.md`, `.claude/`, `.mcp.json`) in the project folder.

## A project's files

```yaml
# .epi/epi.yaml
version: 1
resources: { cpu: 1, memory: 256mb, max_duration: 5m }
workflows:
  fix-issue:
    inputs: [issue]                 # commands read it as $EPI_INPUT_ISSUE
    steps:
      - agent: { spec: .epi/specs/fix-issue.md }   # Claude Code works on this file
      - wait: Check what the AI did   # optional: pauses until you run "epi resume"
      - run: npm test
    keep:                           # everything else is lost with the container
      branch: "epi/*"               # what changed, as a branch in your repository
      files: [report/]
hooks:
  after_start: ./scripts/seed-db.sh # before the steps
  before_collect: ./scripts/report.sh   # after the steps, also if one failed
requests:                           # what the project wants to reach. Leave it out for no network at all
  ai: true                          # the Anthropic API, paid with your key
  network: [registry.npmjs.org]
  secrets:
    - { name: STRIPE_TEST_KEY, host: api.stripe.com }
```

`.devcontainer/devcontainer.json` is the usual [dev container](https://containers.dev) file. Epi uses `image`, or `build` with a Dockerfile, and `containerEnv`, `onCreateCommand`, `updateContentCommand`, `postCreateCommand` and `postStartCommand`. It refuses settings that would weaken the isolation, such as `privileged` or `mounts`. `features` are supported too (below).

- **Images** are built within the same network limits as the run, and are reused until the Dockerfile or its files change. `docker image prune -a --filter label=dev.epi.image` removes the ones that are not in use.
- **Agent steps** need `claude` in the image, for example from `npm install -g @anthropic-ai/claude-code`, and `ai: true` in the requests.
- **Pauses** happen between steps. After 30 minutes the container is destroyed and the project folder is saved. `epi resume` then continues in a new container: the setup runs again, and what a step changed outside the project folder is lost. A saved run is kept for 7 days.
- **Branches** need `git` in the image. The container can't push. Epi brings the changes back and creates the branch next to your own work, without touching your files. You decide whether to push it.

The [schema](backend/schema/src/main/resources/dev/epi/schema/epi-v1.schema.json) lists every setting.

## Features

Dev container [`features`](https://containers.dev/features) add tools to the image without a Dockerfile:

```json
{
  "image": "mcr.microsoft.com/devcontainers/base:noble",
  "features": {
    "ghcr.io/devcontainers/features/node:1": { "version": "22" },
    "ghcr.io/anthropics/devcontainer-features/claude-code:1": {}
  }
}
```

- They come from `ghcr.io` (more registries with `epi.feature-registries`), or from a folder of the project, such as `"./my-tool"` for `.devcontainer/my-tool/`.
- Their scripts run in the image build, inside the same closed network as everything else. So list the hosts they download from under `requests.network` in `.epi/epi.yaml`, such as your distribution's package servers, `github.com` and `registry.npmjs.org`. If a build fails, `bin/epi audit` lists the hosts that were refused.
- Refused: features that need `privileged`, more capabilities, mounts or their own entry point (Docker-in-Docker, for example), features with their own setup commands, and `overrideFeatureInstallOrder`.
- They are installed for `root`, while you work as another user. Tools installed for everyone work; ones installed into root's home folder don't.

## Runs from the app

The app takes a project from its git address, so it works with what you pushed, not with the files on your computer. For private projects and for pushing, add a line such as `GIT_TOKEN_GITHUB_COM=...` to `~/.epi/secrets`. The name has the server's host in capitals, with `_` for every other character. Give the token access to the contents of the repositories that you need and nothing more. Containers never get it.

When a run is over, the app shows its changes, and a button pushes them as a new branch. It never changes a branch that exists.

The costs are estimates: how long containers ran, times the prices in `application.yaml`, plus the AI requests that the gateway counted. Containers on your computer cost nothing.

## Network and secrets

`epi run` shows you a project's requests and asks for your approval. If they change later, it asks again.

- **Hosts.** A container reaches approved hosts through a proxy, on ports 80 and 443. Everything else fails, and `epi audit` shows the attempt.
- **Secrets.** Put real values in `~/.epi/secrets`, one `NAME=value` on each line. The container gets a placeholder in the variable `NAME`. The proxy puts the real value into request headers for the host you approved, and nowhere else.
- **AI.** Put `ANTHROPIC_API_KEY` in the same file. Programs that follow `ANTHROPIC_BASE_URL`, such as Claude Code, work without seeing the key.

### What the AI provider sees

Epi replaces secrets and personal data in AI requests with placeholders such as `EPI_EMAIL_3f9a…`, and puts the real values back into the answers, so the work in the container is not affected. If that fails, the request is not sent.

It finds keys, tokens, passwords, email addresses, phone numbers, card numbers, bank accounts and similar values by their form. **It does not find everything.** In our own test set it misses 4 of 25 values: a postal address, a person's name, a birth date and a password that is an ordinary word. It does not hide source code, and it can't look into images or PDF files. Don't put real customer data in a project.

Programs must follow the usual `HTTPS_PROXY` variable; Java, Maven and Node.js are set up for it too. If your company's network signs its own certificates, put its authority in `~/.epi/extra-ca.pem` and restart Epi. A host that you approve can receive anything the container can read, so approve only hosts that you trust with the project.

## Secrets in the app

Besides the file, you can enter secrets in the app (**Secrets** on a workspace) or with `bin/epi secret set NAME --workspace demo`. Leave out `--workspace` for one that everything may ask for. They are stored encrypted, and their values are never shown again. A workspace's own secret wins over one for all, and that over the file. So each workspace can have its own `ANTHROPIC_API_KEY`, git token or MCP token.

A secret still reaches only what the repository's `requests` ask for and you approve. An MCP server that reads its token from a variable, such as `${CONFLUENCE_TOKEN}` in `.mcp.json`, gets the placeholder, and the gateway puts the real value into its HTTPS requests to that host.

The key that encrypts them is `~/.epi/vault-key`, or a secret in AWS Secrets Manager on AWS. Without it they can't be read again.

## Costs, metrics and warnings

The gateway counts the tokens of every AI request, of runs and of workspaces, and prices them with the list in `application.yaml`. It is an estimate: check it against your provider's bill. `GET /v1/metrics`, with the backend's token, gives runs, tokens, cost, connections and warnings in Prometheus's format.

The gateway also looks at what is new in each AI request for signs of a **prompt injection** or a jailbreak, such as a web page that tells the AI to ignore its instructions, and adds a warning to the run's audit (`epi audit`, or the run's page). It knows common wordings, and fingerprints of the 666 published jailbreak prompts that the red-team tool [garak](https://github.com/NVIDIA/garak) ships (`tools/jailbreak-fingerprints.py` makes the list).

By default it only warns. Start Epi with `EPI_GUARD=block` to refuse such requests. Blocking looks at the whole conversation, so a session that was refused once stays refused until you start a new one, and a project file that merely quotes an attack is refused too.

It misses what is new or worded differently: when it knew the fingerprints of only half of the published prompts, it found about 7 in 10 of the other half. No filter makes an AI safe against this. What protects you is what the machine can reach: approve few hosts and give secrets that can do little.

## Containers on AWS

`--on aws` starts each container as an [AWS Lambda MicroVM](https://docs.aws.amazon.com/lambda/latest/dg/microvms-launching.html), a small virtual machine of its own. Use an AWS account that has nothing else in it. With the AWS CLI signed in to it as an administrator:

```sh
bin/epi-aws create 20 you@example.com   # dollars per month, and where AWS sends its budget alerts
bin/epi-server
bin/epi run examples/hello greet --on aws
```

Epi itself still runs on your computer then. It must stay on, and projects with `requests` don't work on AWS, because the gateway isn't there. Workspaces work the same way, with `--on aws` or **Where** in the app. To put the backend, its database and the gateway on AWS too:

```sh
bin/epi-aws deploy                      # prints where to enter your secrets, in AWS Secrets Manager
bin/epi-aws restart                     # after each change of the secrets
bin/epi-aws connect                     # opens a tunnel, and prints how to use the CLI and the app through it
```

Runs then go on while your computer is off. `connect` needs [AWS's plugin for tunnels](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html). `bin/epi-aws undeploy` removes this part with its database, and `bin/epi-aws remove` removes everything.

- **What it creates** is in [network.yaml](infra/aws/network.yaml) and [backend.yaml](infra/aws/backend.yaml). The containers' network has no internet and no DNS, and leads only to the gateway. Nothing accepts connections from the internet. The key in `~/.epi/aws` can only run Epi's containers.
- **Fixed costs.** `deploy` costs about $50 to $60 a month, even when nothing runs. Without it, almost all of the cost is the containers' time.
- **Spending.** No run starts once this month's estimate for containers and AI reaches the limit that you gave to `create`. Runs that already started go on. The estimate leaves out the fixed costs, stored images and paused containers. AWS's budget alerts use the same number but count everything, so with `deploy`, choose one that has room for the fixed costs.
- **Images** are built for ARM, and are kept until you remove everything. For a project that needs x86, add `EPI_AWS_ARCHITECTURE=X86_64` to `~/.epi/aws`, and `deploy` again if you use it.

## What to expect

- A container has no access to your files and no root user. Files that git ignores are not copied into it.
- Stopping the CLI with Ctrl-C stops the run. If the CLI is killed, the run finishes by itself.
- If the backend is killed, it destroys what was left behind as soon as it is running again. The container also stops by itself at its maximum duration.
- Docker containers share your computer's kernel, so don't use the local way for code that you believe is hostile.

## The code

| Folder | What it is |
| --- | --- |
| `agent/` | The small Go program inside each container that runs the steps, keeps the terminals and serves SSH |
| `backend/schema/` | Reads and checks the project's files |
| `backend/runner/` | The runner interface and its Docker and AWS versions, with tests that both must pass |
| `backend/control-plane/` | The backend: API, run states, logs and cleanup |
| `backend/cli/` | The `epi` command |
| `backend/obfuscator/` | Hides secrets and personal data from the AI provider |
| `app/` | The app, in React. `npm run dev` starts it with live changes |
| `gateway/` | The outbound proxy and the AI route |
| `infra/local/` | What `bin/epi-server` starts |
| `infra/aws/` | What `bin/epi-aws` creates |
| `tests/hostile/` | A project that tries to get out, run on every change |
| `tests/ai/` | A project that Claude Code works on, with a stand-in for the AI |
| `tests/real/` | The project files for two projects made by others, in Python and Go |
| `tests/aws/` | A stand-in for AWS, and what runs `backend.yaml` in Docker with it |

Run the tests with `go test ./...` in `agent/`, `mvn verify` in `backend/`, and then `tests/end-to-end.sh` and `tests/end-to-end.sh aws`. The second needs Python with PyYAML. `AwsAccountTest` runs only if the variables from `~/.epi/aws` are set, and costs a little money.
