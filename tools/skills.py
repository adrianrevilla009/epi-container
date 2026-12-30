#!/usr/bin/env python3
"""Copies the public skills that Epi offers from their repositories. The list of them is skills.json.

  tools/skills.py copy             copy each skill again from the commit that the list names
  tools/skills.py news             say which skills changed since that commit
  tools/skills.py news superpowers show what changed in the skills of one source
  tools/skills.py copy superpowers take over the newest commit of one source

Read what changed before you copy it: a skill tells an AI what to do. Then run the tests of the control plane, which
refuse a skill that Epi would not load. Nothing that is copied is ever run here.
"""
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile

TARGET = pathlib.Path(__file__).resolve().parent.parent / "backend/control-plane/src/main/resources/skills"
LIST = TARGET / "skills.json"


def git(folder, *arguments):
    # Without the person's own settings, so that no filter or hook of theirs runs on these files.
    done = subprocess.run(["git", "-c", "core.hooksPath=/dev/null", "-c", "core.symlinks=true", "-C", str(folder), *arguments],
                          check=True, capture_output=True, text=True, errors="replace",
                          env={"PATH": "/usr/bin:/bin:/usr/local/bin", "GIT_LFS_SKIP_SMUDGE": "1", "GIT_TERMINAL_PROMPT": "0",
                               "HOME": str(folder), **{name: value for name, value in os.environ.items()
                                                       if "proxy" in name.lower() or name in ("GIT_SSL_CAINFO", "SSL_CERT_FILE")}})
    return done.stdout


def fetch(source, commit, folder):
    """Gets one commit, or the newest with HEAD."""
    folder.mkdir(parents=True)
    git(folder, "init", "-q")
    git(folder, "fetch", "-q", "--depth", "1", f"https://github.com/{source['repository']}", commit)
    git(folder, "checkout", "-q", "FETCH_HEAD")
    return git(folder, "rev-parse", "HEAD").strip()


def checksum(folder):
    """The backend calculates the same from what it loads."""
    whole = hashlib.sha256()
    for file in sorted((file for file in folder.rglob("*") if file.is_file()), key=lambda file: str(file.relative_to(folder))):
        whole.update(f"{file.relative_to(folder)}\n{hashlib.sha256(file.read_bytes()).hexdigest()}\n".encode())
    return whole.hexdigest()


def adapt(skill, folder):
    """Its name becomes its folder's, and it does not decide what the AI may do without asking."""
    file = folder / "SKILL.md"
    before, settings, text = file.read_text().split("---\n", 2)
    settings = re.sub(r"^allowed-tools:.*\n(?:[ \t-].*\n)*", "", settings, flags=re.M)
    settings = re.sub(r"^name:.*$", f"name: {skill['name']}", settings, flags=re.M)
    file.write_text("---\n".join([before, settings, text]))


def copy(listed, only):
    with tempfile.TemporaryDirectory() as temporary:
        for name, source in listed["sources"].items():
            if only and name not in only:
                continue
            clone = pathlib.Path(temporary) / name
            source["commit"] = fetch(source, "HEAD" if only else source["commit"], clone)
            shutil.rmtree(TARGET / name, ignore_errors=True)
            (TARGET / name).mkdir(parents=True)
            for text, names in {"LICENSE": ("LICENSE", "LICENSE.md"), "NOTICE": ("NOTICE",)}.items():
                for file in (clone / each for each in names):
                    if file.is_file() and not file.is_symlink():
                        shutil.copyfile(file, TARGET / name / text)
            for skill in (skill for skill in listed["skills"] if skill["source"] == name):
                folder = clone / skill["path"]
                if folder.is_symlink() or any(file.is_symlink() for file in folder.rglob("*")):
                    sys.exit(f"{skill['name']} has a link, so it was not copied")
                copied = TARGET / name / skill["name"]
                shutil.copytree(folder, copied)
                adapt(skill, copied)
                skill["checksum"] = checksum(copied)
            print(f"{name}: {source['commit'][:10]}")
    LIST.write_text(json.dumps(listed, indent=2, ensure_ascii=False) + "\n")


def news(listed, only):
    with tempfile.TemporaryDirectory() as temporary:
        for name, source in listed["sources"].items():
            if only and name not in only:
                continue
            clone = pathlib.Path(temporary) / name
            newest = fetch(source, "HEAD", clone)
            if newest == source["commit"]:
                print(f"{name}: nothing new")
                continue
            git(clone, "fetch", "-q", "--depth", "1", f"https://github.com/{source['repository']}",
                source["commit"])
            print(f"{name}: {source['commit'][:10]} to {newest[:10]}")
            for skill in (skill for skill in listed["skills"] if skill["source"] == name):
                changed = git(clone, "diff", "--no-ext-diff", *([] if only else ["--shortstat"]), source["commit"], newest, "--",
                              skill["path"])
                if changed:
                    print(changed if only else f"  {skill['name']}:{changed.rstrip()}")


commands = {"copy": copy, "news": news}
if len(sys.argv) < 2 or sys.argv[1] not in commands:
    sys.exit(__doc__)
content = json.loads(LIST.read_text())
for wrong in set(sys.argv[2:]) - set(content["sources"]):
    sys.exit(f"There is no source '{wrong}'. There are: {', '.join(content['sources'])}")
commands[sys.argv[1]](content, sys.argv[2:])
