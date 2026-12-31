# Epi guide

Everything about using, configuring and changing Epi. Change this guide in the same pull request as the code it describes; `tests/check-docs.py` fails in CI when a command, setting, API address or variable is missing here.

- [What Epi is](#what-epi-is)
- [Install and start](#install-and-start)
- [Your first workspace](#workspaces), its [editor](#editor-in-the-browser), the [preview of a web app](#preview-of-a-web-app) in it, and [prebuilt ones](#prebuilt-workspaces) that start sooner
- [Tools](#tools) to install, and [skills](#skills-for-the-ai): instructions for the AI in your workspace, of others or [your own](#your-own-skills)
- [A project's files](#a-projects-files) and [features](#features)
- [Runs](#runs), and [triggers](#triggers) that start them
- [Secrets](#network-and-secrets)
- [Choosing the AI: programs and models](#choosing-the-ai), also [your own](#your-own-models)
- [The AI: privacy, costs and warnings](#costs-metrics-and-warnings), and [budgets](#budgets-and-alerts)
- [Health](#health): whether Epi itself works, and how it was
- [Each machine](#each-machine): how much CPU, memory and disk a workspace or run uses
- [Middleware](#middleware): how fast AI requests and connections are, what fails, and what is hidden
- [Command reference](#command-reference)
- [Settings reference](#settings-reference)
- [HTTP API](#http-api)
- [AWS](#containers-on-aws)
- [When something fails](#when-something-fails)
- [Working on Epi](#working-on-epi)

## What Epi is

Epi creates containers from a git repository, with the tools and the AI configuration that the repository describes. You work in them yourself (a **workspace**), or they run a list of steps on their own (a **run**) and are then destroyed. Containers run in Docker on your computer, or on AWS with the same project files. **The AWS way has never run in a real account yet**, only against a stand-in that follows Amazon's documentation.

```
 you ── app (browser) / epi (CLI) ──> backend ──> container (your repo + tools + the Epi agent)
                                        │              │ no network of its own
                                     Postgres          ├─> proxy ──> approved hosts
                                                       └─> AI route ──> hides values, counts tokens ──> Anthropic, or your own model
```

| Part | What it does |
| --- | --- |
| Backend | API and app, run states, approvals, secrets, costs, cleanup |
| Container | The image of your project, with the Epi agent for steps, terminals and SSH |
| Proxy | The only way out. Lets through approved hosts and puts secrets into requests for them |
| AI route and obfuscator | Adds the API key, sends each request to Anthropic or to a model of your own, hides secrets and personal data, counts tokens, warns about prompt injections |

## Install and start

You need Docker 28 or newer, Java 21, git and an SSH client. No AWS account is needed. Download `epi-<version>.tar.gz` from the [releases](https://github.com/adrianrevilla009/epi-container/releases), and the file `.sha256` beside it if you want to check the download:

```sh
sha256sum -c epi-*.tar.gz.sha256      # on a Mac: shasum -a 256 -c
tar -xzf epi-*.tar.gz && cd epi-*/
bin/epi-server            # starts Postgres, backend, proxy, AI route and obfuscator in Docker
bin/epi app               # prints a link that opens the app and logs you in
git init -q examples/hello   # Epi runs projects that are git repositories
bin/epi run examples/hello greet --input name=Ada --on local
```

`bin/epi-server stop` stops everything and keeps the database. `bin/epi-server logs` follows the logs. The app and API listen on `http://127.0.0.1:7600`, only on this computer.

**A new version:** unpack it beside the old one and run its `bin/epi-server`. It replaces the running one and brings the database up to date. Your workspaces, secrets and settings stay, because they are in Docker and in `~/.epi/`, not in the folder. Runs that are going on are stopped, and running workspaces are saved first. Then delete the old folder, and run `bin/epi ssh-config` again if you use it, because it names the folder. Don't go back to an older version: it doesn't know the newer database. `bin/epi --version` says which one you have.

### Build it from the code

This also needs Maven, Go 1.26 or newer and Node.js 22.12 or newer. In a clone of the repository:

```sh
mvn -f backend/pom.xml package -DskipTests
bin/epi-server
```

After you pull new code, do both again. It uses the same database and settings as a release.

### The first start

The first start creates `~/.epi/` with the login token (`token`), the key that encrypts secrets (`vault-key`) and a secrets file (`secrets`). Keep `vault-key`: without it the entered secrets can't be read again.

To use Claude, add `ANTHROPIC_API_KEY=...` to `~/.epi/secrets`, or enter it as a secret in the app. It must be an API key; a Claude subscription login is not supported. [Your own models](#your-own-models) need no key.

The app has these pages: **Workspaces**, **Configurations** (repositories to choose from), **Runs** (where you also start a new run), **Triggers** (which start runs for you), **Models** (your own), **Secrets** (those for all), **Approvals** and **Costs** (with your budgets). A run's page shows its log, changes and audit.

## Workspaces

In the app, under **Workspaces**, save one: a name, a git address, a branch, where it runs, and after how many minutes without use it stops. **Start** reads the repository's newest commit, asks you to approve what it wants to reach, and boots a machine with it. **Open** gives you terminals in the browser. What runs in a terminal, such as an AI agent, goes on when you close the page. The same from a terminal:

```sh
bin/epi workspace create demo https://github.com/you/project --idle 30m   # "--root" adds root and Docker
bin/epi workspace start demo
bin/epi shell demo --terminal agent1    # one of the same terminals as in the browser
bin/epi ssh demo                        # plain SSH; "-L 3000:localhost:3000" reaches a server inside
bin/epi workspace stop demo
```

To change files in the browser, use the [editor](#editor-in-the-browser).

**VS Code** itself (or another editor that connects over SSH): add the output of `bin/epi ssh-config demo` to `~/.ssh/config`, then connect to the host it names with the *Remote - SSH* extension. Connecting starts a stopped workspace. Set `remote.SSH.localServerDownload` to `always`, so VS Code's server is copied from your computer and not downloaded from inside. The image needs glibc and git, so not an Alpine image.

**Saved configurations.** Under **Configurations** you save a repository once, with its branch, its idle time, its [skills](#skills-for-the-ai) and whether it gets root and Docker. Then choose it for each new workspace. In a terminal: `bin/epi config save shop https://github.com/you/shop-machine --idle 1h`, and then `bin/epi workspace create demo --config shop`. A workspace copies the settings when you create it, so changing or deleting a configuration does not change workspaces that exist.

**Check a configuration** before you use it, with **Check** on its card or `bin/epi config check shop` (a git address works too). It reads the newest commit, starts nothing, and lists everything at once:

- **Problems**, with which nothing would start: mistakes in the project's files, a missing Dockerfile or spec, a model that you don't have, invalid JSON in `.mcp.json` or `.claude/settings.json`, more than this Epi allows.
- **Warnings**: secrets that you have not entered, settings without effect, [skills](#skills-for-the-ai) that the project has under the same name, and MCP servers whose host is not under `requests`.
- What it will ask you to approve, and its workflows.

**Test the build too** (`--build`) then builds the image, carries out the hooks and setup commands in a machine like a new workspace's, and destroys it. That is a run called `check`, with a log to read. It needs your approval like a workspace, uses only the secrets for all, and costs the machine's time on AWS.

A configuration can also keep [prebuilt workspaces](#prebuilt-workspaces) ready.

**Change a workspace** with **Edit** while it is stopped, or with `bin/epi workspace edit demo --idle 2h`. It keeps its project folder and secrets, and the change applies at the next start. A new branch only decides which configuration files the machine is made from: the project folder stays on the branch that it was on. The address can't be changed, because the project folder came from it.

- **Idle** means that no SSH connection is open, no [preview](#preview-of-a-web-app) asked for anything, nobody used the [editor](#editor-in-the-browser), and nothing was typed or printed in a terminal for the time you set. A page that only shows a quiet terminal or an open file does not count.
- **What is kept** between starts is the project folder, `/workspace`, with its git history. Everything else is lost, also the home folder, so a login or shell history there is gone after a stop.
- **Changes to the configuration** in the repository apply at the next start, also those to the Dockerfile and its files. The project folder keeps your version of the files, so `git pull` there brings them up to date.
- **Git push** works from inside if you added a `GIT_TOKEN_…` secret (below). The container only sees a placeholder.
- A workspace stops by itself, and keeps its project folder, after 7 days at the latest, or after somewhat less than 8 hours on AWS, which ends every MicroVM then. Start it again to go on.

A workspace needs only `.devcontainer/devcontainer.json`. Add `.epi/epi.yaml` for `resources`, `requests` and `hooks`. Claude Code finds its own files (`CLAUDE.md`, `.claude/`, `.mcp.json`) in the project folder.

### Editor in the browser

**Open the editor** on a running workspace's page shows its project folder in an editor made from the same parts as VS Code (Monaco), with colours for common languages, find and replace, and several cursors. Nothing is installed in the workspace, so it works with every image.

| Part | What it does |
| --- | --- |
| **Files** | Open, create, rename and delete. A new file's path can have new folders in it |
| **Search** | Finds a text in all files. Capital letters make no difference |
| **Changes** | What is different from the last commit, in each git repository of the project folder, side by side. You can edit there too. Handy to review what an AI did. It needs `git` in the image |
| **Terminal** | The terminal `main` below the file. Commit and push there |

`Ctrl+S` saves, `Ctrl+P` finds a file by its name, `Ctrl+Shift+F` searches in files and `F1` lists all commands. On a Mac, use `Cmd` for `Ctrl`.

- **Files that change meanwhile**, because an AI or a command works on them, are shown anew within seconds. If you typed something in one that is not saved, Epi keeps yours and asks: compare the two, take the new one, or replace it with yours. Saving never silently overwrites what somebody else wrote.
- **What is not saved** exists only in this browser tab. It survives a visit to Epi's other pages and a stop of the workspace, but not closing or reloading the tab, which the browser warns about.
- **Typing keeps the workspace running**, like saving and searching. Only looking at a file does not.
- **Limits.** It opens text in UTF-8 up to 2 MB, and nothing outside `/workspace`. Search skips files over 1 MB, stops after 500 lines, and, like finding files by name, leaves out what `.gitignore` names. Repositories are found up to 4 folders deep.
- It has no VS Code extensions, no debugger, and no knowledge of a language beyond its colours (JSON is also checked). For those, connect VS Code itself, as above.

### Tools

Epi can install programs in a workspace, so that your project's files don't have to. Tick them under **Tools**, when you save a configuration or a workspace. In a terminal:

```sh
bin/epi tools                                      # all of them, with their versions and what each may reach
bin/epi config save shop https://github.com/you/shop-machine --tools claude-code,github,java:21
bin/epi workspace edit demo --tools node:22        # replaces the list. --tools "" removes all
```

| Name | What you get | Secret |
| --- | --- | --- |
| `claude-code`, `opencode` | `claude` or `opencode`, and the [AI](#choosing-the-ai), as with `ai: true` in the requests | `ANTHROPIC_API_KEY`, unless the workspace uses [your own models](#your-own-models) |
| `github` | `gh`, and git with your repositories on GitHub | `GH_TOKEN` |
| `java:25`, `java:21`, `java:17` | The JDK (Eclipse Temurin), Maven, and Maven Central | |
| `node:24`, `node:26`, `node:22` | Node.js, npm and its registry | |
| `python:3.14`, `python:3.15`, `python:3.13`, `python:3.12` | Python, pip and PyPI | |
| `go` | Go and the servers for its modules | |
| `terraform` | Terraform and the registry of its providers | |
| `aws` | The AWS CLI, such as for LocalStack | |
| `kubectl` | `kubectl`. Add your cluster's address to `requests` | |
| `browser` | Chrome for Testing as `chromium`, with what it needs from the system. Playwright finds it with `channel: "chrome"`, and Puppeteer by itself | |

- **A tick is also your approval.** The app and `epi tools` show the hosts of each tool, and the workspace may reach them without another question. Only you can tick, never the repository. What the project itself asks for still needs [your approval](#network-and-secrets).
- **Secrets.** Enter `GH_TOKEN` under [Secrets](#secrets-in-the-app), for all or for one workspace. The workspace only has a placeholder, and the real token goes to GitHub alone. What runs in the workspace can do with it what the token allows, so give a fine-grained token for only the repositories and rights that you need. Without the secret the workspace does not start, and says so.
- **Versions.** Without one, such as `java`, you get the first of the table. Epi names the exact release and the checksum of every file, and refuses a file that is another one. New releases come with new versions of Epi.
- **The image** must be based on Debian, Ubuntu or another Linux with glibc, so not on Alpine. It needs `curl` or `wget` with `ca-certificates`, and `unzip` for `go`, `terraform`, `aws` and `browser`. If one is missing, Epi installs it with `apt-get`, which only works if `requests.network` has your distribution's package servers. The image `mcr.microsoft.com/devcontainers/base:noble` has all of it.
- **They win over the image's own.** The files are in `/opt/epi-tools`, with links in `/usr/local/bin`.
- **The first start takes longer**, because the image is built with them. After that it is reused.
- **AWS.** `aws` and Terraform can't use Epi's secrets to sign in to an AWS account: they compute a signature from the key itself, and the workspace only has a placeholder.
- **Only workspaces get them**, not [runs](#runs). For those, use [features](#features) or a Dockerfile.

### Skills for the AI

A skill is a set of instructions that an AI program reads when a task fits it, such as how to look for the cause of a bug or how to write a Spring test. Epi brings copies of almost 800 from 46 public repositories, most of them popular ones or those of the maker of a product. Tick those you want under **Skills for the AI**, when you save a configuration or a workspace. You can add [your own](#your-own-skills) too. In a terminal:

```sh
bin/epi skills spring security                      # those with these words. Without words, all of them
bin/epi config save shop https://github.com/you/shop-machine --skills java-junit,find-bugs
bin/epi workspace edit demo --skills java-junit     # replaces the list. --skills "" removes all
```

| Group | For example |
| --- | --- |
| Working method | `systematic-debugging`, `diagnosing-bugs`, `test-driven-development` |
| Planning and design | `grilling`, `prd`, `cqrs-implementation` |
| Git and GitHub | `git-advanced-workflows`, `github-actions-hardening`, `changelog-generator` |
| Testing | `playwright-expert`, `k6-trend-analysis`, `testing-strategy` |
| Writing | `documentation-and-adrs`, `doc-coauthoring`, `pr-writer` |
| Java and Spring | `java-junit`, `spring-boot-testing`, `spring-boot-4-migration` |
| Quarkus and Micronaut | `401-frameworks-quarkus-core`, `402-frameworks-quarkus-rest`, `404-frameworks-quarkus-security` |
| Databases | `postgresql-table-design`, `elasticsearch-esql`, `redis-core` |
| Web | `frontend-design`, `react-best-practices`, `vue` |
| Infrastructure | `multi-stage-dockerfile`, `helm-charts`, `terraform-style-guide` |
| AWS | `aws-cdk`, `aws-compute`, `aws-messaging-and-streaming` |
| Google Cloud and Azure | `cloud-run-basics`, `gke-networking`, `azure-static-web-apps` |
| Monitoring | `observability-and-instrumentation`, `prometheus-configuration`, `grafana-dashboards` |
| Security | `security-threat-model`, `secret-scanning`, `semgrep-rule-creator` |
| Python | `async-python-patterns`, `fastapi-templates`, `python-anti-patterns` |
| Go | `golang-code-style`, `golang-concurrency`, `golang-data-structures` |
| .NET | `dotnet-webapi`, `optimizing-ef-core-queries`, `analyzing-dotnet-performance` |
| Mobile and Kotlin | `kotlin-patterns`, `swiftui`, `expo-router` |
| Other languages | `bash-defensive-patterns`, `rust-async-patterns`, `shellcheck-configuration` |
| Data | `airflow-dag-patterns`, `data-quality-frameworks`, `dbt-transformation-patterns` |
| AI tools | `mcp-builder`, `rag-implementation`, `llm-evaluation` |
| Product and business | `write-spec`, `sprint-planning`, `roadmap-update` |
| Games | `game-ai`, `game-feel`, `game-ui-ux` |

- **Nothing is ticked** until you do it. A workspace copies the ticks of its configuration, and a change applies at the next start.
- **Your project stays as it is.** The skills are in `/epi/files/skills`, read-only and outside of `/workspace`, so git never sees them. The skills in the project's own `.claude/skills` keep working beside them.
- **In Claude Code** a skill is called `/<source>:<name>`, such as `/superpowers:systematic-debugging`, and Claude also uses it by itself when it fits. The image needs Claude Code 2.1.280 or newer; older ones ignore the skills. Epi passes them in `CLAUDE_CODE_PLUGIN_DIRS` and keeps what your project sets there.
- **In OpenCode** it has only its name. If the project has a skill of the same name, OpenCode takes the ticked one. **Check** warns about that.
- **They cost tokens.** The description of each ticked skill is part of every conversation, and its text is added when the AI uses it. The app shows about how many. Many skills also make it harder for the AI to choose, so tick the few that fit the project.
- **Some have a note**, such as "For Spring Boot 3", when they don't fit every project.
- **Only workspaces get them**, not the agent steps of [runs](#runs).
- **What a skill needs is not added**: a program must be in the image or [ticked](#tools), and a host under `requests.network`. Nothing in a skill can widen what the workspace may reach.

#### Your own skills

Epi can also offer the skills of your own git repositories, which say how you and your team work. Add one on the page **Skills** of the app with **New source**: a name, such as `team`, and its address. Or in a terminal:

```sh
bin/epi skill-source add team https://github.com/you/skills     # --branch for another branch or a tag
bin/epi config save shop https://github.com/you/shop-machine --skills team:code-style,java-junit
bin/epi skill-source news team                                  # what changed in the repository since then
```

Its skills are then the first group under **Skills for the AI**, for every configuration and workspace.

- **Every folder with a `SKILL.md` is a skill**, wherever it is in the repository, so one that has them for its own use in `.claude/skills` works too. The name of the folder is the name of the skill, in small letters, digits and `-`. `SKILL.md` must begin with settings between two lines of `---`, with a `description`. Its value may have a colon in it, as Claude Code allows. If only the top of the repository has a `SKILL.md`, the whole repository is one skill.
- **The name of the source goes before it**: you tick `team:code-style`, and Claude Code calls it `/team:code-style`. So yours can have the name of a public one. OpenCode knows only `code-style`, and **Check** warns if two ticked skills are the same there.
- **Epi copies them, and only when you say so.** A push to the repository changes nothing by itself, so nobody who can push there changes what your AI does without you.
- **The page says when there is something new.** Epi asks each repository for a newer commit every hour, and when you click **Look for changes**. If skills changed, **Show the changes** lists which are new, changed or removed, with every line, and **Take over these changes** copies exactly what you read. Workspaces get it at their next start. In a terminal, `bin/epi skill-source news team` shows the same, and ends with the command that takes it over.
- **Private repositories** need the token for their server under [Secrets](#secrets-in-the-app), for all workspaces: `GIT_TOKEN_GITHUB_COM` for GitHub.
- **Some are left out**, and the source's card says which and why. The rules are those for public skills: only text files, no links, no invisible characters, no hooks, and no commands that are carried out on loading. `allowed-tools` is removed from the copy, so the AI program asks as usual. A skill can have 1 MB, and a source 10 MB and 500 skills.
- **If a ticked skill is gone** after an update, the card names the workspaces and configurations that have it. They don't start until you edit and save them. A source can be removed once nothing of it is ticked.
- **Nobody checks them but you.** Add only repositories that you trust, and read what others wrote before you tick it.

#### Where the public skills are from

**Can they be trusted?** A skill can tell the AI to do anything that the AI can do in that workspace, so treat it like code of others. Epi never downloads a public one while you work: they are part of Epi, each from a fixed commit with a checksum, and an update is a pull request that shows every changed line. Before they were added, all their scripts were read, most have none, and every file was searched for uploads, tracking, use of secrets, hidden characters and orders to hide something from you. The texts themselves were only searched, not all read from start to end, so read a skill (its link is beside it) before you use it for something important. Epi refuses to start with a skill that has hooks, gives itself permission for tools, runs commands when it is loaded, has files that are not text, or doesn't match its checksum.

**Where they are from:** [obra/superpowers](https://github.com/obra/superpowers) (MIT), [mattpocock/skills](https://github.com/mattpocock/skills) (MIT), [anthropics/skills](https://github.com/anthropics/skills) (Apache-2.0), [addyosmani/agent-skills](https://github.com/addyosmani/agent-skills) (MIT), [getsentry/skills](https://github.com/getsentry/skills) (Apache-2.0), [hashicorp/agent-skills](https://github.com/hashicorp/agent-skills) (MPL-2.0), [sivaprasadreddy/sivalabs-agent-skills](https://github.com/sivaprasadreddy/sivalabs-agent-skills) (MIT), [rrezartprebreza/spring-boot-skills](https://github.com/rrezartprebreza/spring-boot-skills) (MIT), [vercel-labs/agent-skills](https://github.com/vercel-labs/agent-skills) (MIT), [wshobson/agents](https://github.com/wshobson/agents) (MIT), [trailofbits/skills](https://github.com/trailofbits/skills) (CC-BY-SA-4.0), [openai/skills](https://github.com/openai/skills) (Apache-2.0), [github/awesome-copilot](https://github.com/github/awesome-copilot) (MIT), [Jeffallan/claude-skills](https://github.com/Jeffallan/claude-skills) (MIT), [affaan-m/ECC](https://github.com/affaan-m/ECC) (MIT), [jabrena/plinth](https://github.com/jabrena/plinth) (Apache-2.0), [apollographql/skills](https://github.com/apollographql/skills) (MIT), [BagelHole/DevOps-Security-Agent-Skills](https://github.com/BagelHole/DevOps-Security-Agent-Skills) (MIT), [decebals/claude-code-java](https://github.com/decebals/claude-code-java) (MIT), [grafana/skills](https://github.com/grafana/skills) (Apache-2.0), [callstackincubator/agent-skills](https://github.com/callstackincubator/agent-skills) (MIT), [anthropics/knowledge-work-plugins](https://github.com/anthropics/knowledge-work-plugins) (Apache-2.0), [supabase/agent-skills](https://github.com/supabase/agent-skills) (MIT), [timescale/pg-aiguide](https://github.com/timescale/pg-aiguide) (Apache-2.0), [redis/agent-skills](https://github.com/redis/agent-skills) (MIT), [ClickHouse/agent-skills](https://github.com/ClickHouse/agent-skills) (Apache-2.0), [elastic/agent-skills](https://github.com/elastic/agent-skills) (Apache-2.0), [mongodb/agent-skills](https://github.com/mongodb/agent-skills) (Apache-2.0), [antfu/skills](https://github.com/antfu/skills) (MIT), [vuejs-ai/skills](https://github.com/vuejs-ai/skills) (MIT), [addyosmani/web-quality-skills](https://github.com/addyosmani/web-quality-skills) (MIT), [stripe/ai](https://github.com/stripe/ai) (MIT), [firebase/agent-skills](https://github.com/firebase/agent-skills) (Apache-2.0), [pulumi/agent-skills](https://github.com/pulumi/agent-skills) (Apache-2.0), [cloudflare/skills](https://github.com/cloudflare/skills) (Apache-2.0), [aws/agent-toolkit-for-aws](https://github.com/aws/agent-toolkit-for-aws) (Apache-2.0), [google/skills](https://github.com/google/skills) (Apache-2.0), [microsoft/azure-skills](https://github.com/microsoft/azure-skills) (MIT), [samber/cc-skills-golang](https://github.com/samber/cc-skills-golang) (MIT), [dotnet/skills](https://github.com/dotnet/skills) (MIT), [Kotlin/kotlin-agent-skills](https://github.com/Kotlin/kotlin-agent-skills) (Apache-2.0), [expo/skills](https://github.com/expo/skills) (MIT), [astronomer/agents](https://github.com/astronomer/agents) (Apache-2.0), [huggingface/skills](https://github.com/huggingface/skills) (Apache-2.0), [coreyhaines31/marketingskills](https://github.com/coreyhaines31/marketingskills) (MIT), [gamedev-skills/awesome-gamedev-agent-skills](https://github.com/gamedev-skills/awesome-gamedev-agent-skills) (Apache-2.0). Each source's licence is next to its skills. Epi changes two things in the copies: `allowed-tools` is removed, so that a skill can't skip the AI program's questions, and `name` is always the name of its folder.

### Preview of a web app

Start your web app in a workspace's terminal, as you do on your own computer. The workspace's page then lists the ports that something listens on, and **Open port 8080** shows the app in a new tab. From a terminal:

```sh
bin/epi preview demo         # prints a link. Add the port if the workspace has more than one
```

Pages, forms, uploads, WebSockets and the live reload of development servers work. Nothing has to be configured, and it makes no difference whether the app listens on `localhost` or on all addresses.

- **Only you can open it.** The link works once, within 2 minutes. The browser that opened it can then use the preview for 12 hours, also after the workspace was stopped and started again. It ends sooner if you log out of the app, or if Epi restarts. Then open it from Epi again.
- **Its address**, such as `http://8080-demo.localhost:7600`, leads to your own computer and works nowhere else. Each app has an address of its own, so its pages can't read Epi's pages or your login.
- **Safari** may not find such addresses. Use Chrome, Edge or Firefox, or `bin/epi ssh demo -L 8080:localhost:8080` and then `http://localhost:8080`. Without Epi in between, that address is open to every program on your computer.
- **What the page does happens in your browser, with your internet connection.** The [approved hosts](#network-and-secrets) limit the container, not the page. A page written by an AI, or by a package that the project uses, could send what the container knows to any address while you look at it. Secrets are only placeholders there. For a project that you don't trust, don't open the preview.
- Each request counts as use of the workspace, so it does not stop for being idle. A page that asks for something again and again, left open, keeps the machine running. A silent WebSocket does not.
- Ports 7070 and 7071 belong to Epi and can't be opened. Only HTTP works, so reach a database with `-L`.

### A configuration repository

A workspace's repository doesn't have to be a project. It can be one that only describes a machine: which tools it has, and which projects to download into it. [`examples/config-repo`](../examples/config-repo) is ready to copy into a repository of your own:

| File | What it does |
| --- | --- |
| `.devcontainer/` | Ubuntu with git, GitHub CLI (`gh`), Node 22 and Claude Code |
| `projects.txt` | The projects to clone into `projects/` |
| `.epi/epi.yaml` | Resources, the hosts to approve, and the hooks |
| `scripts/pre-init.sh` | Clones the projects, on the first start |
| `scripts/pre-configure.sh` | At every start: clones new ones, fetches the rest. Install their dependencies here |
| `scripts/pre-destroy.sh` | Before the machine stops: says what was not pushed |

- **Private projects** on the same server as the configuration repository use the same `GIT_TOKEN_…` secret, so it needs access to all of them. Projects on another server can only be cloned if they are public, with their host under `requests.network`.
- **`gh`** is not signed in. To use it on your account, ask for a secret for `api.github.com` under `requests.secrets`, such as `{ name: GH_TOKEN, host: api.github.com }`, and save its value.
- The projects are inside `/workspace`, so they are kept between starts, with what you have not committed. They count towards `epi.limits.max-saved-size`.

### Hooks of a machine

| Hook | When |
| --- | --- |
| `pre_init` | Once, at the first start of a project folder. It runs again at the next start if it failed |
| `pre_configure` | At every start, after `pre_init` |
| devcontainer commands, such as `postCreateCommand` | At every start, after `pre_configure` |
| `after_start` | At every start, last |
| `pre_destroy` | Before a workspace's machine stops, and before its folder is saved |

A hook that fails at the start stops the start. A failing `pre_destroy` is written to the log and the machine stops all the same. Each can take up to `epi.limits.max-hook-duration`. They run as the machine's user, with `sudo` in a machine that has root.

### Prebuilt workspaces

The first start of a workspace can take minutes: the image is built, the repository is cloned, and the hooks download projects and dependencies. Tick **Prebuilt workspaces** on a configuration, and Epi does this ahead of time:

```sh
bin/epi config save shop https://github.com/you/shop-machine --prebuild
bin/epi config list                     # "ready" once it is done
bin/epi workspace create demo --config shop
bin/epi workspace start demo            # its log says whether it used the prebuilt folder
```

Epi starts a machine like a new workspace's, carries out all hooks and setup commands, keeps its project folder and destroys the machine. The first start of a new workspace then takes that folder and goes on like any later start: `pre_init` is not repeated, all other hooks run again and find their work done.

**What it is made from.** Each folder remembers its commit, address, branch, place and whether it has root. A workspace starts from it only if all of these are the same as its own. So the folder also serves workspaces with these settings that were not made from the configuration.

| When | What happens |
| --- | --- |
| The repository gets a new commit, whatever it changes | Within a minute Epi begins a new folder. Until that is ready, workspaces start the normal way |
| The folder is 18 hours old | Epi makes a new one, because hooks may download what the repository doesn't show, such as the projects in `projects.txt`. It is never used after 24 hours |
| The new commit asks for more than you approved | Nothing is built until you approve it, with **Prebuild now** or `bin/epi config prebuild shop` |
| The setup fails | The configuration shows why. Epi tries again after an hour, or at once with **Prebuild now** or a new commit |

- **Only the project folder** (`/workspace`) is kept, as between the starts of any workspace, and the image. What hooks put into the home folder is made again at each start. Let tools keep their downloads in the project folder, such as Maven with `"MAVEN_OPTS": "-Dmaven.repo.local=/workspace/.cache/m2"` in `containerEnv`.
- **Secrets.** It is built with those for all workspaces, not with a workspace's own. Containers only see placeholders, which are new for each start. So a hook that writes one into a file must do that at every start, not in `pre_init`.
- **Workspaces that exist** are not affected. They keep their own project folder.
- **Costs.** On your computer it takes time and disk space, up to `epi.limits.max-saved-size` for each configuration, and one of the places in `epi.limits.max-running` while it is built. On AWS each build is paid like a run. Budgets that stop runs stop it too.
- It only works while Epi is running. After a longer break, the first start can be a normal one.

### Root and Docker

A machine normally runs without root, and Docker doesn't work in it. Tick **Root and Docker** when you save a workspace (`--root`) for a machine where you can `sudo apt-get install …` and use `docker` and `docker compose`.

> **What you give up.** On your computer such a machine is a privileged container: whatever runs in it, such as a package a project installs or an AI agent, can take control of your computer and read your secrets. Use it only for repositories you trust. The repository can't switch it on. Only the person who saves the workspace can.

- The image needs `apt-get`, so Debian or Ubuntu. Epi adds `sudo` and Docker to it, so the build needs your distribution's package servers under `requests.network`.
- Docker starts before the hooks. Images you pull are lost when the machine stops.
- The network limits still apply to what goes through them. To pull images, list the registry's hosts under `requests.network`, such as `registry-1.docker.io`, `auth.docker.io` and `production.cloudflare.docker.com`.
- To reach the network from a container inside, run it with `--network host` (`network_mode: host` in Compose, `docker build --network host`), and pass it `HTTP_PROXY` and `HTTPS_PROXY`.
- Runs never have root, except the one that tests the build of a configuration with **Root and Docker**.
- On AWS it asks for all operating system capabilities of the MicroVM. This has not been tried on a real AWS account.

## A project's files

```yaml
# .epi/epi.yaml
version: 1
resources: { cpu: 1, memory: 256mb, max_duration: 5m }
workflows:
  fix-issue:
    inputs: [issue]                 # commands read it as $EPI_INPUT_ISSUE
    steps:
      - agent: { spec: .epi/specs/fix-issue.md }   # Claude Code works on this file. "program" and "model" choose others
      - wait: Check what the AI did   # optional: pauses until you run "epi resume"
      - run: npm test
    keep:                           # everything else is lost with the container
      branch: "epi/*"               # what changed, as a branch in your repository
      files: [report/]
hooks:                              # pre_init, pre_configure and pre_destroy are for workspaces, see above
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
- **Agent steps** need `ai: true` in the requests, and their program in the image: `claude`, for example from `npm install -g @anthropic-ai/claude-code`, or `opencode`, from `npm install -g opencode-ai`.
- **Pauses** happen between steps. After 30 minutes the container is destroyed and the project folder is saved. `epi resume` then continues in a new container: the setup runs again, and what a step changed outside the project folder is lost. A saved run is kept for 7 days.
- **Branches** need `git` in the image. The container can't push. Epi brings the changes back and creates the branch next to your own work, without touching your files. You decide whether to push it.

The [schema](../backend/schema/src/main/resources/dev/epi/schema/epi-v1.schema.json) lists every setting.

## Features

Dev container [`features`](https://containers.dev/features) add tools to the image without a Dockerfile. For a workspace, [ticking a tool](#tools) is easier if it is in that list. Features also work for runs, and there are many more of them:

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

## Runs

A run executes one workflow of `.epi/epi.yaml` in a fresh container. From your computer's files with `epi run <folder> <workflow>`, or from a git address in the app (**Runs**, then a new run).

A run goes through `REQUESTED`, `PROVISIONING`, `PREPARING`, `RUNNING`, `COLLECTING` and `DESTROYED`. It can also be `PAUSED` (the container is frozen), `SAVED` (the container is gone and the run can continue in a new one) or `FAILED`.

The app takes a project from its git address, so it works with what you pushed, not with the files on your computer. For private projects and for pushing, add a line such as `GIT_TOKEN_GITHUB_COM=...` to `~/.epi/secrets`. The name has the server's host in capitals, with `_` for every other character. Give the token access to the contents of the repositories that you need and nothing more. Containers never get it.

When a run is over, the app shows its changes, and a button pushes them as a new branch. It never changes a branch that exists.

The costs are estimates: how long containers ran, times the prices in `application.yaml`, plus the AI requests that the gateway counted. Containers on your computer cost nothing.

## Triggers

A trigger starts a workflow without you: at a time, or for a new issue or pull request on GitHub. Make them on the page **Triggers**, or in a terminal:

```sh
bin/epi trigger save nightly https://github.com/you/project update-libraries --schedule "0 3 * * 1-5"
bin/epi trigger save fix-issues https://github.com/you/project fix-issue --issues --label epi \
  --input 'issue={title}: {body}'
bin/epi trigger save review https://github.com/you/project review --pull-requests --input 'number={number}'
bin/epi trigger list                      # what they started, and why something did not start
bin/epi trigger start fix-issues --number 12   # now, also for an old issue or one that failed
```

They only work **while Epi is running**. Your computer needs no address that GitHub can reach, because Epi asks GitHub every minute.

| Starts | When | The workflow comes from |
| --- | --- | --- |
| `--schedule` | At the times of a cron expression: minute, hour, day, month and weekday, or a word such as `@daily`. In your computer's time zone, or that of `--zone`. If both a day and a weekday are given, both must match | The newest commit of `--branch`, or of the default branch |
| `--issues` | Once for each issue that is opened, or that gets the `--label` | The same |
| `--pull-requests` | For each pull request, and again for each new commit in it. Not for drafts. `--branch` takes only those into that branch, `--label` only those with a label | The pull request's own commit |

**Inputs** can have `{number}`, `{title}`, `{body}`, `{author}` and `{url}` in them, and for pull requests also `{branch}`, `{base}` and `{commit}`. They reach commands as variables, like all inputs. A text is cut after 20,000 characters.

**What starts nothing:**

- What was there when you saved the trigger, or came while it was paused.
- Issues and pull requests of people who don't belong to the repository (GitHub's *owner*, *member* or *collaborator*), also with the label, and those of bots. In a public repository anybody can write an issue, and with it instructions for your AI. If you have read one, `trigger start` with its number starts it all the same. A member who hides their membership in the organization can look like a stranger.
- Projects that ask for more than you approved. Epi asks for the approval when you save the trigger. If a commit asks for something else later, the run does not start by itself. `trigger start` or **Start now** shows you what it wants and asks. A new approval replaces the one before, also for the project's other triggers and runs.
- A schedule whose run before is not over, also if that one waits for you.
- More than 50 runs of one trigger within 24 hours (`epi.triggers.max-per-day`), and anything that a [budget](#budgets-and-alerts) stops.

If a trigger can't start something, you get an [alert](#budgets-and-alerts). If Epi was off at a scheduled time, that run starts once when Epi is back, and so do those for issues and pull requests that came in the meantime.

**The token.** For private repositories, the token in `GIT_TOKEN_GITHUB_COM` also needs read access to *Issues* and *Pull requests*. Public ones work without a token, but then Epi asks only every 5 minutes, because GitHub allows few requests. A GitHub Enterprise Server works with its own `GIT_TOKEN_…`. GitLab and others only work with a schedule.

**Results** wait for you on the run's page, where you can push its changes. Epi writes nothing on GitHub by itself. If a workflow should read a pull request's changes or comment on it, let the project ask for a token of its own, and call GitHub from a step:

```yaml
requests:
  secrets: [{ name: GH_TOKEN, host: api.github.com }]
workflows:
  review:
    inputs: [number]
    steps:
      - run: >-
          curl -fsS -H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github.diff"
          "https://api.github.com/repos/you/project/pulls/$EPI_INPUT_NUMBER" >changes.diff
      - agent: { spec: .epi/specs/review.md }
```

## Choosing the AI

Two programs work with Epi without any setup: **Claude Code** (`claude`) and [**OpenCode**](https://opencode.ai) (`opencode`, tested with 1.19). Put one or both into the image. Epi tells them through variables where the AI is and which model to start with, also in a workspace's terminals. Others work if they speak Anthropic's API and follow `ANTHROPIC_BASE_URL` and `ANTHROPIC_AUTH_TOKEN`. Codex and Gemini CLI speak other languages, which Epi does not support.

| Where | How to choose the model |
| --- | --- |
| A workspace or configuration | **AI model** in its settings, or `--model`. Empty for the program's own default |
| One step of a workflow | `agent: { spec: plan.md, program: opencode, model: qwen }` |
| While you work | `claude --model qwen`, or `/models` in OpenCode |

A model is one of yours, by the name you gave it, or one of Claude's, such as `claude-opus-5-6`. So a workflow can let a small model summarise and Claude write the code.

**If a workspace's model is one of yours, only yours can be used in it.** Requests for Claude are refused, nothing goes to Anthropic, and no API key is needed. The same goes for a run in which every agent step names a model of yours. To use both in one workspace, leave its model empty or choose one of Claude's, and switch while you work.

## Your own models

Any server that speaks Anthropic's Messages API works. [Ollama](https://docs.ollama.com/api/anthropic-compatibility) does, from version 0.14. You register the server's address and the model's name there, not a folder: Ollama looks after the files.

```sh
ollama list                              # what your models are called
bin/epi model add qwen qwen3-coder:30b   # a name of your choice, and Ollama's. The app has the page Models for this
bin/epi model test qwen                  # asks it something, and says how long it took
bin/epi workspace create demo https://github.com/you/project --model qwen
```

- **Address.** Without `--url` it is `http://localhost:11434`, Ollama on your computer. Epi's programs run in containers, so on **Linux** Ollama must also listen for them: start it with `OLLAMA_HOST=172.17.0.1` (the usual address of Docker's own network on your computer), or `0.0.0.0`, which lets your whole network use it. A firewall can block it too. On **macOS and Windows** Docker Desktop reaches it as it is.
- **Context.** Coding programs send long requests, and Ollama's default is only 4,000 tokens on a graphics card with less than 24 GB. Ollama recommends [at least 64,000](https://docs.ollama.com/context-length): start it with `OLLAMA_CONTEXT_LENGTH=64000`, and give Epi the same number with `--context`. In a workspace that starts with Claude, use `CLAUDE_CODE_MAX_CONTEXT_TOKENS=64000 claude --model qwen`, because Claude Code can't know it otherwise.
- **The model** must support tools. Small ones make mistakes with them, so expect them to suit small tasks.
- **Privacy.** Secrets and personal data are hidden in these requests too, and they are checked for prompt injections.
- **Costs.** Their tokens are counted, at a price of zero.
- **On AWS** (`bin/epi-aws deploy`) Epi can't reach your computer. Only a model with an address that can be reached from there works.
- Epi sends no key to such a server, so a service that needs one does not work.

## Network and secrets

`epi run` shows you a project's requests and asks for your approval. If they change later, it asks again.

- **Hosts.** A container reaches approved hosts through a proxy, on ports 80 and 443. Everything else fails, and `epi audit` shows the attempt.
- **Secrets.** Put real values in `~/.epi/secrets`, one `NAME=value` on each line. The container gets a placeholder in the variable `NAME`. The proxy puts the real value into request headers for the host you approved, and nowhere else.
- **AI.** Put `ANTHROPIC_API_KEY` in the same file. Programs that follow `ANTHROPIC_BASE_URL`, such as Claude Code, work without seeing the key. See [choosing the AI](#choosing-the-ai).

### What the AI provider sees

Epi replaces secrets and personal data in AI requests with placeholders such as `EPI_EMAIL_3f9a…`, and puts the real values back into the answers, so the work in the container is not affected. If that fails, the request is not sent.

It finds keys, tokens, passwords, email addresses, phone numbers, card numbers, bank accounts and similar values by their form. **It does not find everything.** In our own test set it misses 4 of 25 values: a postal address, a person's name, a birth date and a password that is an ordinary word. It does not hide source code, and it can't look into images or PDF files. Don't put real customer data in a project.

Programs must follow the usual `HTTPS_PROXY` variable; Java, Maven and Node.js are set up for it too. If your company's network signs its own certificates, put its authority in `~/.epi/extra-ca.pem` and restart Epi. A host that you approve can receive anything the container can read, so approve only hosts that you trust with the project.

## Secrets in the app

Besides the file, you can enter secrets in the app: on the page **Secrets** for everything, and under **Secrets** on a workspace for that one. In a terminal use `bin/epi secret set NAME`, with `--workspace demo` for one workspace. They are stored encrypted, and their values are never shown again. A workspace's own secret wins over one for all, and that over the file. So each workspace can have its own `ANTHROPIC_API_KEY`, git token or MCP token.

A secret still reaches only what the repository's `requests` ask for and you approve. An MCP server that reads its token from a variable, such as `${CONFLUENCE_TOKEN}` in `.mcp.json`, gets the placeholder, and the gateway puts the real value into its HTTPS requests to that host.

The key that encrypts them is `~/.epi/vault-key`, or a secret in AWS Secrets Manager on AWS. Without it they can't be read again.

## Costs, metrics and warnings

The gateway counts the tokens of every AI request, of runs and of workspaces, and prices them with the list in `application.yaml`. It is an estimate: check it against your provider's bill. `GET /v1/metrics`, with the backend's token, gives runs, tokens, cost, connections, warnings and [health](#health) in Prometheus's format.

### Budgets and alerts

On the page **Costs**, or with `bin/epi budget set 50`, you say what you want to spend in a calendar month (in UTC), for everything or for one workspace. It counts the same estimate: containers and AI, without AWS's fixed costs. Epi looks every 30 seconds, and raises an alert at **50, 80 and 100%**, each once a month. If you change the budget, they start again.

- **Where alerts go.** They show at the top of the app until you press **OK** or change the budget. To get them elsewhere, save a web address as the secret `EPI_ALERT_WEBHOOK`, on the page **Secrets**. Epi posts `{"text": "..."}` to it, which Slack, Mattermost and Google Chat accept, and Discord if you add `/slack` to its address. `bin/epi budget test` sends a test. What can't be sent is tried again for a day.
- [Triggers](#triggers) that could not start something raise alerts too, and so do [parts of Epi](#health) that stop working and [machines](#each-machine) that are nearly full.
- **Stop at 100%** (`--stop`) also refuses new runs and starts of workspaces, and AI requests that cost money. Machines that already run go on, as do your own models, so a little more than the budget can be spent.
- `EPI_MONTHLY_SPEND`, the limit that AWS needs, raises the same alerts. Nothing new starts once it is reached, but AI requests of what runs go on.

### Warnings

The gateway also looks at what is new in each AI request for signs of a **prompt injection** or a jailbreak, such as a web page that tells the AI to ignore its instructions, and adds a warning to the run's audit (`epi audit`, or the run's page). It knows common wordings, and fingerprints of the 666 published jailbreak prompts that the red-team tool [garak](https://github.com/NVIDIA/garak) ships (`tools/jailbreak-fingerprints.py` makes the list).

By default it only warns. Start Epi with `EPI_GUARD=block` to refuse such requests. Blocking looks at the whole conversation, so a session that was refused once stays refused until you start a new one, and a project file that merely quotes an attack is refused too.

It misses what is new or worded differently: when it knew the fingerprints of only half of the published prompts, it found about 7 in 10 of the other half. No filter makes an AI safe against this. What protects you is what the machine can reach: approve few hosts and give secrets that can do little.

## Health

The page **Health** has two tabs. **Epi** shows whether Epi itself works, and how it was in the last 24 hours, 7 or 30 days, and **Middleware** shows [what went through the gateway](#middleware). In a terminal, `bin/epi health` shows the parts, and ends with code 1 if one has a problem, for use in scripts.

Epi tries each of its parts every 30 seconds:

| Part | It has a problem when |
| --- | --- |
| Database | it does not answer |
| Docker, AWS | Epi can't ask it which containers exist |
| Network proxy | it does not answer, or can't reach the backend |
| AI route | a request to it does not get to the backend and back |
| Hiding of secrets and personal data | the service does not answer. No AI request goes out then |
| Answers of the AI | the last 5 messages to an AI failed at the provider or at your own model, all within 15 minutes. Requests that the program itself got wrong don't count |
| Disk space | less than 2 GB are free where Epi saves project folders. On your computer, that is Docker's disk |
| Starts of runs and workspaces | the last 3 that ended within a day failed before they could begin |

- **Alerts.** After two failed attempts in a row you get one [alert](#budgets-and-alerts), at the top of the app and at your web address. When the part works again, the alert leaves the app, and the web address gets a message.
- **If the database is gone**, there is nowhere to look up your web address, and the app can't check your login. `bin/epi health` still works then. The alert comes once the database is back.
- **If the backend itself is gone**, nobody is there to tell you. The strips on the page show such times in grey later, if they were longer than about 100 seconds, and they don't count as time in which a part worked. To be told, let something outside of Epi ask `GET /v1/health`.
- **The AI provider** is not tried, because that would cost money. Epi looks at the answers that your programs got instead.
- **The graphs** show how runs and workspaces ended, how long they took from your click until they were ready (the median, with the time to build an image or to wait for a free place), and how many containers existed at once. Outages are kept for 90 days.

`GET /v1/metrics` has the same for Prometheus: `epi_part_up` is 1 or 0 for each `part`, `epi_outages` counts what the last 90 days had, and `epi_runs_ended_total`, `epi_starts_total` and `epi_start_seconds_total` are for the graphs.

### Middleware

Every AI request and every connection of a container goes through Epi's gateway, so Epi can measure them without anything in your project. The page **Health**, tab **Middleware**, shows it for all runs and workspaces together. It has nothing of what was said: only times, numbers, names of models and hosts, and why something failed.

| Measured | What it means |
| --- | --- |
| Error rate | requests that failed at the provider or at your own model, of those that failed or were answered. What Epi refused, or the program itself stopped, is counted apart |
| Until the first word | from when a message left Epi until the first piece of its answer came. For an answer in one piece, that is its beginning |
| Until the end of the answer | from when it left Epi until the answer was complete |
| Added by Epi | what Epi's service needed to read the request and hide values in it, before it went out |
| Tokens per second | the median of how fast the answer came, once it had begun |
| Hidden from the AI | requests in which something was hidden, and how many different values of each kind. A conversation is sent again with every message, so the same value counts in each |
| Network | connections that were opened, blocked because nobody approved the host, or allowed but failed, and the time to connect |

- **Percentiles.** The median is the time that half of the messages stayed under, and 95% and 99% say how slow the slowest were. Times are only of messages that got a complete answer, and the times to connect are rounded up to steps such as 20, 50 or 100 ms.
- **A connection can carry many requests**, and Epi counts it once. It does not measure how long a website takes to answer.
- **Limits.** Epi keeps this for 92 days, or until the run or workspace is deleted. It stores at most 10,000 AI requests a day of each run or start of a workspace, and names at most 1,000 hosts of it, so that no container can fill the database.
- **Prometheus** gets `epi_ai_results_total` (by `model`, with `(others)` for names that never gave an answer, and `result`: `ANSWERED`, `PROVIDER`, `EPI` or `CALLER`, whoever ended it), `epi_gateway_results_total` (`OPENED`, `BLOCKED` or `FAILED`), and the histograms `epi_ai_first_seconds`, `epi_ai_answer_seconds` and `epi_ai_overhead_seconds`, from which it makes its own percentiles.

### Each machine

The page of a workspace, and that of a run, show how much of its CPU, memory and disk the container uses, in the last hour, 24 hours or 7 days. A run keeps its graphs after it is over. A workspace also shows its own part of what went through the gateway.

- **Measured** every 30 seconds, by Epi's agent in the container, and kept for 7 days. A graph shows the average of the CPU, and the most of memory and disk. A short peak between two looks is not in it.
- **Memory** is without the files that Linux only keeps there until somebody needs the space.
- **The disk** is the one with the project folder. On your computer that is your computer's own disk, with everything else on it, because Docker gives a container no disk for itself. On AWS it is the machine's.
- **Alerts.** You get an [alert](#budgets-and-alerts) when a container uses 90% of its memory for a minute, when a program in it was ended because the memory was full, and on AWS when 90% of its disk is used. For more memory, change `resources` in `.epi/epi.yaml`. On your computer, a full disk is one of the parts that [Health](#health) looks at.
- **Prometheus** gets `epi_container_cpu_cores`, `epi_container_memory_bytes`, `epi_container_memory_limit_bytes`, `epi_container_disk_bytes` and `epi_container_disk_size_bytes` of what runs now, by `run` and `project`.

What your own app measures is not in here. Look at it with the tools of your project, such as a Grafana in the workspace, through a [preview](#preview-of-a-web-app).

## Command reference

`bin/epi` talks to the backend. `bin/epi <command> --help` shows every option.

| Command | What it does |
| --- | --- |
| `epi app` | Prints a link that opens the app and logs you in |
| `epi validate <folder>` | Checks a project's files without running anything |
| `epi approve <folder>` | Approves what a project wants to reach |
| `epi run <folder> <workflow>` | Runs a workflow. `--on local` or `--on aws`, `--input name=value`, `--out <folder>`, `--detach` |
| `epi list` | Shows the newest runs |
| `epi logs <run> [-f]` | Shows a run's log, `-f` follows it |
| `epi diff <run>` | Shows what a paused or finished run changed |
| `epi results <run>` | Downloads the kept files and creates the branch. `--out`, `--project` |
| `epi audit <run>` | Shows what a run was granted, what it tried to reach, and warnings |
| `epi pause <run>` | Pauses a run after its current step |
| `epi resume <run>` | Continues a paused run |
| `epi destroy <run>` | Stops a run and destroys its container |
| `epi config save <name> <git address>` | Adds or replaces a configuration. `--branch`, `--on`, `--idle 30m`, `--model`, `--root`, `--skills a,b`, `--tools a,b`. `--prebuild` keeps [prebuilt workspaces](#prebuilt-workspaces) ready, `--approve` approves for it without asking |
| `epi tools` | Shows the [tools](#tools) that Epi can install in a workspace |
| `epi skills [words]` | Shows the [skills](#skills-for-the-ai) that a workspace can get, or those with all of the words |
| `epi skill-source add <name> <git address>` | Adds or replaces a repository with [your own skills](#your-own-skills), and copies them. `--branch` |
| `epi skill-source list` | Shows your sources with their skills, and what was left out |
| `epi skill-source news <name>` | Looks for a newer commit, and shows what it changes in the skills |
| `epi skill-source update <name>` | Copies the skills of the newest commit. `--commit` only if it is the one that `news` showed |
| `epi skill-source remove <name>` | Removes a source that no workspace or configuration uses |
| `epi config list` | Shows your configurations |
| `epi config check <name or git address>` | Says what is wrong with its files. `--build` also tries to make the machine, `--approve` approves without asking. Options of `config save` win over the saved ones |
| `epi config prebuild <name>` | Makes a new prebuilt project folder now. `--approve` approves without asking |
| `epi config delete <name>` | Removes one. Workspaces made from it stay |
| `epi preview <workspace> [port]` | Prints a link that opens a [web app](#preview-of-a-web-app) of a running workspace |
| `epi workspace create <name> <git address>` | Saves a workspace. `--branch`, `--on`, `--idle 30m`, `--model`, `--root`, `--skills a,b`, `--tools a,b`. `--config <name>` instead of the address takes a configuration, and the other options win over it |
| `epi workspace edit <name>` | Changes a stopped workspace. `--branch`, `--on`, `--idle`, `--model`, `--skills a,b`, `--tools a,b`, `--root` or `--no-root` |
| `epi workspace list` | Shows your workspaces |
| `epi workspace start <name>` | Starts its machine. `--approve` approves without asking |
| `epi workspace stop <name>` | Saves the project folder and removes the machine |
| `epi workspace delete <name>` | Removes a stopped workspace and its saved folder |
| `epi shell <name>` | Opens a terminal. `--terminal <id>` picks or creates one |
| `epi ssh <name> [command]` | Connects with SSH. `-L port:host:port` forwards a port |
| `epi ssh-config <name>` | Prints what to add to `~/.ssh/config` |
| `epi secret set <NAME>` | Adds or replaces a secret, asked for or read from standard input. `--workspace` |
| `epi secret list` | Shows the names of the secrets. `--workspace` |
| `epi secret remove <NAME>` | Removes a secret. `--workspace` |
| `epi model add <name> <model>` | Adds or replaces a model of your own. `--url`, `--context` |
| `epi model list` | Shows your models |
| `epi model test <name>` | Asks it something small, which also loads it |
| `epi model remove <name>` | Removes it. Its server keeps it |
| `epi trigger save <name> <git address> <workflow>` | Adds or replaces a trigger. One of `--schedule "0 9 * * 1-5"`, `--issues` or `--pull-requests`. `--input name=value`, `--label`, `--branch`, `--zone`, `--on`, `--approve` |
| `epi trigger list` | Shows your triggers, and the newest things they dealt with |
| `epi trigger start <name>` | Starts it now. `--number` says for which issue or pull request, `--approve` approves without asking |
| `epi trigger pause <name>` | Starts nothing until you resume it |
| `epi trigger resume <name>` | Goes on, without what came in the meantime |
| `epi trigger delete <name>` | Removes it. Its runs stay |
| `epi budget set <dollars>` | Sets a monthly budget for everything. `--workspace` for one, `--stop` to stop at 100% |
| `epi budget list` | Shows your budgets, what is used, and the newest alerts |
| `epi budget remove` | Removes the budget for everything, or that of `--workspace` |
| `epi budget test` | Sends a test alert |
| `epi health` | Shows whether each [part of Epi](#health) works. Ends with code 1 if one has a problem |

The CLI finds the backend through `EPI_URL` and the login token through `EPI_TOKEN_FILE` or `EPI_TOKEN`.

## Settings reference

### `.epi/epi.yaml`

| Setting | Meaning | Default |
| --- | --- | --- |
| `version` | Always `1` | required |
| `resources.cpu` | Processors, at least 0.25 | 1 |
| `resources.memory` | Such as `512mb` or `4gb` | 2gb |
| `resources.max_duration` | Such as `30s`, `20m`, `2h`. The run ends then | 1h |
| `hooks.pre_init` | Command at the first start of a project folder | none |
| `hooks.pre_configure` | Command at every start, before the container's setup | none |
| `hooks.after_start` | Command after the container's setup, before the steps | none |
| `hooks.before_collect` | Command after the steps, also if one failed | none |
| `hooks.pre_destroy` | Command before a workspace's machine stops | none |
| `workflows.<name>.inputs` | Names that `--input` must give. Read as `$EPI_INPUT_<NAME>` | none |
| `workflows.<name>.steps` | Each has one of `run`, `agent` or `wait`, and may have `timeout` | required |
| `agent.spec` | The file that says what to do | required |
| `agent.program` | `claude` or `opencode` | `claude` |
| `agent.model` | One of [your own models](#your-own-models) or of Claude's | the program's own |
| `workflows.<name>.keep.branch` | Branch name for the changes, `*` stands for the run | none |
| `workflows.<name>.keep.files` | Files and folders to bring back | none |
| `requests.ai` | Use the Anthropic API with your key, and your own models | false |
| `requests.network` | Hosts the container may reach | none |
| `requests.secrets` | `{ name, host }`: a secret that is only sent to that host | none |

### `.devcontainer/devcontainer.json`

| Setting | What Epi does |
| --- | --- |
| `image` or `build` (`dockerfile`, `context`, `args`, `target`) | Exactly one is required. `ADD` is not allowed in the Dockerfile |
| `features` | Installed in the image build, see [features](#features) |
| `containerEnv`, `remoteEnv` | Variables. A value that refers to another variable is left out |
| `onCreateCommand`, `updateContentCommand`, `postCreateCommand`, `postStartCommand` | Run at each start, in this order |
| `postAttachCommand`, `containerUser`, `remoteUser`, `workspaceFolder` | No effect, with a warning |
| `privileged`, `capAdd`, `securityOpt`, `mounts`, `workspaceMount`, `runArgs`, `initializeCommand` | Refused, they would weaken the isolation |
| `dockerFile`, `dockerComposeFile`, `overrideFeatureInstallOrder`, `build.options` | Not supported |

### Server variables

Set these before `bin/epi-server`.

| Variable | Meaning | Default |
| --- | --- | --- |
| `EPI_HOME` | Folder for token, keys and secrets | `~/.epi` |
| `EPI_PORT` | Port of the app and API | 7600 |
| `EPI_NAME` | Name of the Docker setup, to run two side by side | `epi` |
| `EPI_DOCKER_SOCKET` | Docker's socket | `/var/run/docker.sock` |
| `EPI_KEEP_PAUSED` | How long a paused run keeps its container | 30m |
| `EPI_MONTHLY_SPEND` | Estimated US dollars per month, then no new runs | no limit |
| `EPI_GUARD` | `warn` or `block` for prompt injections | `warn` |
| `EPI_AI_URL` | Where AI requests go | `https://api.anthropic.com` |
| `EPI_PRIVATE_HOSTS` | Hosts that may have a private address | none |

More settings are in [application.yaml](../backend/control-plane/src/main/resources/application.yaml):

| Setting | Default |
| --- | --- |
| `epi.limits.max-running` | 4 runs and workspaces at once |
| `epi.limits.max-cpu`, `max-memory` | 8, 16GB |
| `epi.limits.max-duration`, `max-hook-duration` | 7h, 15m |
| `epi.limits.keep-saved`, `max-saved-size` | 7d, 1GB |
| `epi.limits.max-result-size`, `max-log-size` | 50MB, 10MB |
| `epi.ai-prices`, `epi.prices` | Prices for the cost estimates |
| `epi.alert-interval` | 30s, how often budgets are looked at |
| `epi.usage-interval` | 30s: how often each [machine](#each-machine) is measured |
| `epi.health.interval`, `min-free-disk` | 30s and 2GB: how often Epi tries its [parts](#health), and how much disk space must be free |
| `epi.triggers.interval`, `github-interval` | 10s and 60s: how often schedules are looked at, and GitHub is asked |
| `epi.triggers.max-per-day` | 50 runs of one trigger within 24 hours |
| `epi.prebuilds.interval` | 60s, how often repositories are asked for a new commit |
| `epi.prebuilds.max-age` | 1d. No workspace starts from an older prebuilt folder, and a new one is made after three quarters of it |
| `epi.skill-sources.interval`, `first-look` | 1h and 1m: how often the repositories of [your own skills](#your-own-skills) are asked for a newer commit, and how long after the start for the first time |
| `epi.feature-registries` | `ghcr.io` |

## HTTP API

The app and CLI use this API on `http://127.0.0.1:7600`. Send `Authorization: Bearer <token from ~/.epi/token>`.

| Address | Purpose |
| --- | --- |
| `POST /v1/projects/look` | Read a project from a git address |
| `POST /v1/runs`, `GET /v1/runs` | Start a run, list runs |
| `GET /v1/runs/{id}` | A run |
| `GET /v1/runs/{id}/events`, `/audit`, `/logs`, `/results`, `/patch` | Its history, audit, log, kept files and changes |
| `POST /v1/runs/{id}/cancel`, `/pause`, `/resume`, `/push` | Act on it. `push` sends the changes to git as a new branch |
| `GET`, `PUT`, `DELETE /v1/approvals` | What projects may reach |
| `GET /v1/runners` | Where containers can run |
| `GET`, `POST /v1/workspaces` | List and save workspaces |
| `GET`, `PATCH`, `DELETE /v1/workspaces/{name}` | One workspace. `PATCH` changes `branch`, `runner`, `idleSeconds`, `model`, `root`, `skills` and `tools` (lists of names, a tool with its version as `java:21`) while it is stopped |
| `GET /v1/tools` | The tools to choose from, with their versions, hosts and secrets |
| `GET /v1/skills` | The skills to choose from, with their source and about how many tokens they cost. Your own begin with their source, such as `team:code-style` |
| `GET /v1/skill-sources`, `PUT`, `DELETE /v1/skill-sources/{name}` | Your repositories with skills: `url` and `branch`. The answer has their `skills`, `leftOut` with the reasons, what is `gone` but still ticked, and which skills a newer commit changes: `news` |
| `POST /v1/skill-sources/{name}/look` | Look for a newer commit now |
| `GET /v1/skill-sources/{name}/news` | What the newer `commit` changes in each skill, with a `diff` |
| `POST /v1/skill-sources/{name}/update` | Copy the skills of its newest commit, or of `commit` if it is the one of the `news` |
| `GET /v1/configurations` | Saved configurations, with their `prebuilds` |
| `PUT`, `DELETE /v1/configurations/{name}` | Add or replace one, and remove it. `prebuild` keeps prebuilt workspaces ready |
| `POST /v1/configurations/{name}/prebuild` | Make a new prebuilt project folder now, as a run |
| `POST /v1/configurations/check` | What is wrong with a repository's files. It takes the settings of a configuration |
| `POST /v1/configurations/try` | Make its machine and destroy it, as a run |
| `GET /v1/models`, `PUT`, `DELETE /v1/models/{name}` | Your own models: `url`, `model` and `context` |
| `POST /v1/models/{name}/test` | Ask one something small |
| `GET /v1/models/claude` | Names of Claude's models, as suggestions |
| `GET /v1/triggers`, `PUT`, `DELETE /v1/triggers/{name}` | Triggers: `event` (`SCHEDULE`, `ISSUE` or `PULL_REQUEST`), `url`, `branch`, `workflow`, `runner`, `inputs`, `schedule`, `zone` and `label` |
| `POST /v1/triggers/{name}/start`, `/pause`, `/resume` | Start it now, for the `number` of an issue or pull request, and stop and go on |
| `GET`, `PUT`, `DELETE /v1/budgets` | Monthly budgets: `workspace` (none for everything), `dollars` and `stops` |
| `GET /v1/alerts`, `POST /v1/alerts/seen`, `POST /v1/alerts/test` | The newest alerts, mark them as seen up to `newest`, and send a test |
| `POST /v1/workspaces/{name}/start`, `/stop` | Start and stop it |
| `POST /v1/workspaces/{name}/files/{action}` | The editor's access to the project folder while it runs: `look`, `read`, `committed`, `write`, `create`, `move`, `delete`, `list`, `search` or `changes`. With `?used=false` it does not count as use |
| `GET /v1/workspaces/{name}/ports` | The ports on which something listens in it, while it runs |
| `POST /v1/workspaces/{name}/previews` | A link that opens the web app on a `port` once |
| `GET`, `PUT`, `DELETE /v1/secrets` | Names of secrets, set and remove. Values are never returned |
| `GET /v1/costs` | Estimated costs by project |
| `GET /v1/health` | Whether each part of Epi works: `ok`, and the `problem` of each of the `parts`. It works without the database, with the token |
| `GET /v1/health/history` | How it was: `?days=` up to 90, and `&zone=Europe/Madrid` for where a day begins |
| `GET /v1/workspaces/{name}/usage`, `GET /v1/runs/{id}/usage` | What the [machine](#each-machine) uses, and used in the last `?hours=`, up to 168 |
| `GET /v1/traffic` | What went through the [gateway](#middleware): the same `?days=` and `&zone=`, and `&workspace=` for one workspace |
| `GET /v1/metrics` | Metrics in Prometheus's format |
| `POST /login`, `POST /v1/login-codes`, `POST`, `DELETE /v1/session` | Logging in the app |

Terminals and SSH go over a WebSocket at `/v1/workspaces/{name}/connect`. Every address under `<port>-<workspace>.localhost` belongs to the [app in that workspace](#preview-of-a-web-app), and the API does not exist there. Addresses under `/internal/` are only for the proxy, AI route and obfuscator, on a port that is not published.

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

- **What it creates** is in [network.yaml](../infra/aws/network.yaml) and [backend.yaml](../infra/aws/backend.yaml). The containers' network has no internet and no DNS, and leads only to the gateway. Nothing accepts connections from the internet. The key in `~/.epi/aws` can only run Epi's containers.
- **Fixed costs.** `deploy` costs about $50 to $60 a month, even when nothing runs. Without it, almost all of the cost is the containers' time.
- **Spending.** No run starts once this month's estimate for containers and AI reaches the limit that you gave to `create`. Runs that already started go on. The estimate leaves out the fixed costs, stored images and paused containers. AWS's budget alerts use the same number but count everything, so with `deploy`, choose one that has room for the fixed costs.
- **Images** are built for ARM, and are kept until you remove everything. For a project that needs x86, add `EPI_AWS_ARCHITECTURE=X86_64` to `~/.epi/aws`, and `deploy` again if you use it.

## What to expect

- A container has no access to your files and no root user, unless you gave a workspace [root and Docker](#root-and-docker). Files that git ignores are not copied into it.
- Stopping the CLI with Ctrl-C stops the run. If the CLI is killed, the run finishes by itself.
- If the backend is killed, it destroys what was left behind as soon as it is running again. The container also stops by itself at its maximum duration.
- Docker containers share your computer's kernel, so don't use the local way for code that you believe is hostile.

## When something fails

| What you see | What to do |
| --- | --- |
| `Could not reach Docker` | Start Docker, then `bin/epi-server` |
| Docker is too old to close a network completely | Update to Docker 28 or newer |
| `need your approval` | `bin/epi approve <folder>`, or approve in the app |
| `The secret NAME is missing` | Add it under the workspace's **Secrets**, or to `~/.epi/secrets` |
| A download fails inside a container or a build | Add the host to `requests.network`. `bin/epi audit <run>` lists refused hosts |
| `can't be reached` or `does not answer` for your own model | Start its server. On Linux, let it listen for containers, see [your own models](#your-own-models) |
| `uses only your own models` | The workspace's **AI model** is one of yours. Empty it to use Claude too |
| `budget … is used up` | Raise or remove it on the page **Costs** |
| Your own model forgets its instructions or never uses tools | Its context is too small, see [your own models](#your-own-models) |
| An AI request is refused as a prompt injection | You run with `EPI_GUARD=block`. Start a new conversation |
| `does not show this` for a trigger | The address is wrong, or the token can't read issues and pull requests. See [triggers](#triggers) |
| A trigger does not start | `bin/epi trigger list` says why. Epi must be running |
| `No prebuilt project folder is ready` in a workspace's log | The newest commit is not prebuilt yet, or that failed: see the configuration's card or `bin/epi config list`. The workspace started the normal way |
| `was started by an older Epi, without the editor` | Stop the workspace and start it again |
| `No web app answers on port` in a preview | The app has stopped, or is still starting. Look at its terminal, then reload |
| `This preview is private` | Open it from the workspace's page again: the 12 hours are over, you logged out, or Epi restarted |
| `There is no skill 'NAME' in this version of Epi` | This version of Epi doesn't have it. Edit the workspace or configuration and save it with the skills that are listed |
| `There is no skill 'NAME' in your skill sources` | The source was updated, and the skill was removed or renamed there. Edit the workspace or configuration and save it |
| `There are no skills in this repository` | No folder has a file `SKILL.md`, in capitals. See [your own skills](#your-own-skills) |
| The app does not open | `bin/epi-server logs`, and use a fresh link from `bin/epi app` |

## Working on Epi

| Folder | What it is |
| --- | --- |
| `agent/` | The small Go program inside each container that runs the steps, keeps the terminals, serves SSH, passes previews on and reads and writes files for the editor |
| `backend/schema/` | Reads and checks the project's files |
| `backend/runner/` | The runner interface and its Docker and AWS versions, with tests that both must pass |
| `backend/control-plane/` | The backend: API, run states, logs and cleanup |
| `backend/cli/` | The `epi` command |
| `backend/obfuscator/` | Hides secrets and personal data from the AI provider |
| `app/` | The app, in React. `npm run dev` starts it with live changes |
| `gateway/` | The outbound proxy and the AI route |
| `infra/local/` | What `bin/epi-server` starts |
| `infra/aws/` | What `bin/epi-aws` creates |
| `backend/control-plane/src/main/resources/skills/` | The copies of public [skills](#skills-for-the-ai), and `skills.json`, which lists them |
| `tools/skills.py` | Updates those copies |
| `tools/tools.py` | Updates the list of [tools](#tools) to their newest releases |
| `tools/release.sh`, `tests/release.sh` | Pack a build as a release, and try the result |
| `tests/hostile/` | A project that tries to get out, run on every change |
| `tests/ai/` | A project that Claude Code and OpenCode work on, with stand-ins for the AI and for Ollama |
| `tests/real/` | The project files for two projects made by others, in Python and Go |
| `tests/aws/` | A stand-in for AWS, and what runs `backend.yaml` in Docker with it |

Run the tests with `go test ./...` in `agent/`, `mvn verify` in `backend/`, and then `tests/end-to-end.sh` and `tests/end-to-end.sh aws`. The second needs Python with PyYAML. `AwsAccountTest` runs only if the variables from `~/.epi/aws` are set, and costs a little money.

**A release** is made by GitHub when a tag such as `v0.2.0` is pushed for a commit of `main`: `git tag v0.2.0 && git push origin v0.2.0`. The workflow `release.yml` builds and tests that commit, packs it, starts the packed one and runs the example with it, and only then publishes it, with the merged pull requests as notes. The first number changes when people have to change something themselves, the second for new features, the third for repairs. Every pull request tries the packing too.

**Tools** are updated with `tools/tools.py`, or `tools/tools.py node go` for some. It writes the newest releases and their checksums to `tools.json`, for Intel and ARM processors, and compares them with what the maker publishes. The AWS CLI, Go and the browser have no published checksum that it can compare, so for those it is the one of what was downloaded. Try the changed ones in a workspace. To add one, give it an entry in `tools.json` and a function in `tools/tools.py`.

**Skills** are updated with `tools/skills.py news <source>`, which shows what changed in its repository, and `tools/skills.py copy <source>`, which takes it over with new checksums. Read every changed line before you open the pull request: it is what an AI will do in somebody's workspace. To add one, put it into `skills.json` with its group and description, and run `tools/skills.py copy`.
