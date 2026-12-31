#!/usr/bin/env python3
"""Fails if docs/guide.md does not name a command, project setting, server variable or API address of the code."""
import json
import pathlib
import re
import sys

root = pathlib.Path(__file__).resolve().parent.parent
guide = (root / "docs/guide.md").read_text()
missing = []


def need(what, name, found=None):
    if not (found if found is not None else f"`{name}`" in guide):
        missing.append(f"{what}: {name}")


def read(path):
    return (root / path).read_text()


for file in (root / "backend/cli/src/main/java").rglob("*.java"):
    group = {"SecretCommands.java": "secret ", "WorkspaceCommands.java": "workspace ",
             "ConfigurationCommands.java": "config ", "ModelCommands.java": "model ",
             "BudgetCommands.java": "budget ", "TriggerCommands.java": "trigger ", "SkillSourceCommands.java": "skill-source "}.get(file.name, "")
    for annotation in re.findall(r'@Command\((.*?)\)\n', file.read_text(), re.S):
        name = re.search(r'name = "([^"]+)"', annotation)
        if not name or "hidden = true" in annotation or name[1] in ("epi", "secret", "workspace", "config", "model", "budget",
                                                                         "trigger", "skill-source"):
            continue
        command = name[1] if name[1] in ("shell", "preview", "ssh", "ssh-config") else group + name[1]
        need("command", f"epi {command}", re.search(rf"`epi {command}[` ]", guide) is not None)


def settings(schema, prefix=""):
    for name, inner in schema.get("properties", {}).items():
        yield prefix + name, name
        yield from settings(inner, prefix + name + ".")


schema = json.loads(read("backend/schema/src/main/resources/dev/epi/schema/epi-v1.schema.json"))
definitions = list(settings(schema)) + [(name, name) for part in ("workflow", "step")
                                        for name in schema["$defs"][part]["properties"]]
for path, name in definitions:
    need("epi.yaml setting", path, re.search(rf"[`.{{ ]{name}[`:., }}]", guide) is not None)

container = read("backend/schema/src/main/java/dev/epi/schema/DevContainer.java")
for names in re.findall(r"(?:UNSAFE|NOT_SUPPORTED_YET|SETUP|NO_EFFECT) =\s*List\.of\((.*?)\);", container, re.S):
    for name in re.findall(r'"(\w+)"', names):
        need("devcontainer.json setting", name)

variables = set()
for path in ("infra/local/compose.yaml", "bin/epi-server"):
    variables |= set(re.findall(r"\$\{(EPI_\w+)", read(path)))
for name in sorted(variables):
    need("variable", name)

for file in (root / "backend/control-plane/src/main/java").rglob("*.java"):
    text = file.read_text()
    if "@RestController" not in text or file.name == "InternalController.java":
        continue
    base = re.search(r'@RequestMapping\("([^"]+)"\)', text)
    for path in re.findall(r'@(?:Get|Post|Put|Patch|Delete)Mapping(?:\((?:path = )?(?:"([^"]*)"|ApiToken\.LOGIN)?[^)]*\))?', text):
        address = (base[1] if base else "") + path
        if not address:
            continue
        # The guide lists the last part of the addresses under a run or workspace on its own.
        last = "/" + address.rsplit("/", 1)[1]
        need("API address", address, address in guide or (address.count("/") > 2 and f"`{last}`" in guide))

if missing:
    print("docs/guide.md lacks:\n  " + "\n  ".join(sorted(set(missing))))
    sys.exit(1)
print("docs/guide.md names every command, setting, variable and API address")
