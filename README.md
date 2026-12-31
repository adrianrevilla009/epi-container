# Epi

Epi creates containers from a git repository, with the tools and the AI configuration that the repository describes. You work in them yourself (a **workspace**), or they run a list of steps on their own (a **run**) and are then destroyed.

It has two parts:

- **The tool** creates containers, runs the steps in them, brings the results back and destroys them. It lives in this repository.
- **The project wrapper** is two files that each project keeps in its own repository: `.epi/epi.yaml` says what to run, and `.devcontainer/devcontainer.json` says in which image.

Containers run in Docker on your computer, or on AWS with the same project files. **The AWS way has never run in a real account yet**, only against a stand-in that follows Amazon's documentation.

## Try it

You need Docker 28 or newer, Java 21, git and an SSH client. Download the newest [release](https://github.com/adrianrevilla009/epi-container/releases), unpack it, and in its folder:

```sh
bin/epi-server                                           # "bin/epi-server stop" stops it
git init -q examples/hello   # Epi runs projects that are git repositories
bin/epi run examples/hello greet --input name=Ada --on local
```

To build it from the code instead, see the [guide](docs/guide.md#build-it-from-the-code).

`bin/epi app` prints a link that opens the app in your browser. There you can start, watch, pause and destroy runs, approve what a project asks for, and see what each project costs.

The kept files are in `epi-results/<run id>/`.

## Documentation

The [guide](docs/guide.md) explains everything: workspaces, the project's files, secrets, costs, the command and settings reference, AWS, and how to work on the code.
