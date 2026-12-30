#!/usr/bin/env python3
"""Brings the tools that Epi offers up to date. The list of them is tools.json, and this writes its "versions".

  tools/tools.py             take over the newest release of each tool
  tools/tools.py node go     only of these

It downloads each new file once for its checksum, for both kinds of processors, which is more than 2 GB for all of them.
It compares it with the checksum that the maker publishes, where there is one. Nothing that is downloaded is run.
"""
import base64
import functools
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

LIST = pathlib.Path(__file__).resolve().parent.parent / "backend/control-plane/src/main/resources/tools/tools.json"
PROCESSORS = ("amd64", "arm64")
NPM = "https://registry.npmjs.org/"
GITHUB = "https://github.com/"
MAVEN = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
APACHE = "https://archive.apache.org/dist/maven/maven-3/"  # the same files as in Maven Central, without its limits
JAVA = ("25", "21", "17")  # the first of each is what a tick without a version means
NODE = ("24", "26", "22")
PYTHON = ("3.14", "3.15", "3.13", "3.12")


def ask(url):
    url = re.sub(f"^{MAVEN}([^/]+)/", rf"{APACHE}\1/binaries/", url)
    # Some servers refuse Python's own name.
    request = urllib.request.Request(url, headers={"User-Agent": "curl/8"})
    return urllib.request.urlopen(request, timeout=120)


@functools.cache
def read(url):
    with ask(url) as answer:
        return answer.read().decode()


def tags(repository, pattern):
    """The tags of a repository on GitHub that fit, the newest last."""
    listed = subprocess.run(["git", "ls-remote", "--tags", "--refs", GITHUB + repository], check=True, capture_output=True, text=True)
    names = [line.rsplit("/", 1)[1] for line in listed.stdout.splitlines()]
    return sorted((name for name in names if re.fullmatch(pattern, name)), key=lambda name: [
        [int(n) for n in re.findall(r"\d+", part)] for part in name.split("+")])


def in_list(url, file):
    """The checksum of a file, from a list of them."""
    return next(line.split()[0] for line in read(url).splitlines() if line.split()[-1].lstrip("*") == file)


def version(exact, *files, name=""):
    return {"name": name, "exact": exact, "files": list(files)}


def file(addresses, folder="", published=("sha256", lambda processor: None)):
    return {"folder": folder, **{processor: {"url": url, "published": (published[0], published[1](processor))}
                                 for processor, url in zip(PROCESSORS, addresses)}}


def npm(names):
    newest = [json.loads(read(NPM + name + "/latest")) for name in names]
    assert newest[0]["version"] == newest[1]["version"], names
    sums = dict(zip(PROCESSORS, (base64.b64decode(each["dist"]["integrity"].removeprefix("sha512-")).hex() for each in newest)))
    return [version(newest[0]["version"], file([each["dist"]["tarball"] for each in newest], published=("sha512", sums.get)))]


def github():
    tag = tags("cli/cli", r"v\d+\.\d+\.\d+")[-1]
    base = f"{GITHUB}cli/cli/releases/download/{tag}/"
    names = {each: f"gh_{tag[1:]}_linux_{each}.tar.gz" for each in PROCESSORS}
    return [version(tag[1:], file([base + names[each] for each in PROCESSORS],
                                  published=("sha256", lambda each: in_list(f"{base}gh_{tag[1:]}_checksums.txt", names[each]))))]


def java():
    maven = tags("apache/maven", r"maven-3\.\d+\.\d+")[-1].removeprefix("maven-")
    archive = f"{MAVEN}{maven}/apache-maven-{maven}-bin.tar.gz"
    published = read(f"{APACHE}{maven}/binaries/apache-maven-{maven}-bin.tar.gz.sha512").split()[0]

    def with_maven(*parts):
        return [*parts, file([archive, archive], "maven", ("sha512", lambda each: published))]

    found = []
    for major in JAVA:
        for tag in reversed(tags(f"adoptium/temurin{major}-binaries", rf"jdk-{major}[\d.]*\+\d+")):
            urls = [f"{GITHUB}adoptium/temurin{major}-binaries/releases/download/{urllib.parse.quote(tag)}/OpenJDK{major}U-jdk_"
                    f"{each}_linux_hotspot_{tag.removeprefix('jdk-').replace('+', '_')}.tar.gz" for each in ("x64", "aarch64")]
            try:
                sums = {each: read(url + ".sha256.txt").split()[0] for each, url in zip(PROCESSORS, urls)}
                break
            except urllib.error.HTTPError as e:
                if e.code != 404:  # some releases are only for other systems
                    raise
        found.append(version(f"{tag.removeprefix('jdk-')}, Maven {maven}", *with_maven(file(urls, "jdk", ("sha256", sums.get))), name=major))
    return found


def node():
    releases = [each["version"] for each in json.loads(read("https://nodejs.org/dist/index.json"))]
    found = []
    for major in NODE:
        newest = next(each for each in releases if each.startswith(f"v{major}."))
        base = f"https://nodejs.org/dist/{newest}/"
        names = dict(zip(PROCESSORS, (f"node-{newest}-linux-{each}.tar.gz" for each in ("x64", "arm64"))))
        found.append(version(newest[1:], file([base + each for each in names.values()], published=(
            "sha256", lambda each: in_list(base + "SHASUMS256.txt", names[each]))), name=major))
    return found


def python():
    tag = tags("astral-sh/python-build-standalone", r"\d{8}")[-1]
    base = f"{GITHUB}astral-sh/python-build-standalone/releases/download/{tag}/"
    listed = read(base + "SHA256SUMS")
    found = []
    for minor in PYTHON:
        full = re.search(rf"cpython-({re.escape(minor)}\.\d+)\+", listed)[1]
        names = dict(zip(PROCESSORS, (f"cpython-{full}+{tag}-{each}-unknown-linux-gnu-install_only.tar.gz" for each in ("x86_64", "aarch64"))))
        found.append(version(full, file([base + urllib.parse.quote(each) for each in names.values()], published=(
            "sha256", lambda each: in_list(base + "SHA256SUMS", names[each]))), name=minor))
    return found


def go():
    newest = tags("golang/go", r"go\d+\.\d+\.\d+")[-1]
    return [version(newest[2:], file([f"https://proxy.golang.org/golang.org/toolchain/@v/v0.0.1-{newest}.linux-{each}.zip" for each in PROCESSORS]))]


def terraform():
    versions = json.loads(read("https://releases.hashicorp.com/terraform/index.json"))["versions"]
    newest = max((each for each in versions if re.fullmatch(r"[\d.]+", each)), key=lambda each: [int(n) for n in each.split(".")])
    base = f"https://releases.hashicorp.com/terraform/{newest}/terraform_{newest}_"
    return [version(newest, file([f"{base}linux_{each}.zip" for each in PROCESSORS], published=(
        "sha256", lambda each: in_list(base + "SHA256SUMS", f"terraform_{newest}_linux_{each}.zip"))))]


def aws():
    newest = tags("aws/aws-cli", r"2\.\d+\.\d+")[-1]
    return [version(newest, file([f"https://awscli.amazonaws.com/awscli-exe-linux-{each}-{newest}.zip" for each in ("x86_64", "aarch64")]))]


def kubectl():
    newest = read("https://dl.k8s.io/release/stable.txt").strip()
    urls = {each: f"https://dl.k8s.io/release/{newest}/bin/linux/{each}/kubectl" for each in PROCESSORS}
    return [version(newest[1:], file(urls.values(), published=("sha256", lambda each: read(urls[each] + ".sha256").strip())))]


def browser():
    # The one that the newest Playwright was tested with.
    archive = json.loads(read(NPM + "playwright-core/latest"))["version"]
    listed = json.loads(read(f"{GITHUB.replace('github.com', 'raw.githubusercontent.com')}microsoft/playwright/v{archive}/packages/playwright-core/browsers.json"))
    newest = next(each["browserVersion"] for each in listed["browsers"] if each["name"] == "chromium")
    return [version(newest, file([f"https://storage.googleapis.com/chrome-for-testing-public/{newest}/{each}/chrome-{each}.zip"
                                  for each in ("linux64", "linux-arm64")]))]


NEWEST = {
    "claude-code": lambda: npm(["@anthropic-ai/claude-code-linux-x64", "@anthropic-ai/claude-code-linux-arm64"]),
    "opencode": lambda: npm(["opencode-linux-x64-baseline", "opencode-linux-arm64"]),
    "github": github, "java": java, "node": node, "python": python, "go": go, "terraform": terraform, "aws": aws,
    "kubectl": kubectl, "browser": browser,
}


def checksum(url, kind, published):
    sums = {"sha256": hashlib.sha256(), kind: hashlib.new(kind)}
    with ask(url) as answer:
        while chunk := answer.read(1 << 20):
            for each in sums.values():
                each.update(chunk)
    if published and sums[kind].hexdigest() != published:
        sys.exit(f"{url} is not what its maker published")
    return sums["sha256"].hexdigest()


def main(names):
    tools = json.loads(LIST.read_text())
    known = {each["url"]: each["sha256"] for tool in tools for one in tool.get("versions", []) for part in one["files"]
             for each in (part[processor] for processor in PROCESSORS)}
    for tool in tools:
        if names and tool["name"] not in names:
            continue
        before = [each["exact"] for each in tool.get("versions", [])]
        versions = NEWEST[tool["name"]]()
        files = [(part, processor) for one in versions for part in one["files"] for processor in PROCESSORS]
        new = {part[each]["url"]: part[each]["published"] for part, each in files if part[each]["url"] not in known}
        with ThreadPoolExecutor(6) as threads:
            known.update(zip(new, threads.map(lambda url: checksum(url, *new[url]), new)))
        for part, processor in files:
            url = part[processor]["url"]
            part[processor] = {"url": url, "sha256": known[url]}
        tool["versions"] = versions
        after = [each["exact"] for each in versions]
        print(f"{tool['name']}: {', '.join(after)}{'' if before == after else '  (new)'}", flush=True)
        LIST.write_text(write(tools))


def write(tools):
    """Short lists on one line, so that a change of a version is a few lines."""
    text = json.dumps(tools, indent=2, ensure_ascii=False)
    text = re.sub(r'\[\s+("[^\[\]{}]*")\s+\]', lambda found: "[" + re.sub(r",\s*\n\s*", ", ", found[1]) + "]", text)
    return re.sub(r'\{\s*("[^{}\[\]]*")\s*\}', lambda found: "{ " + re.sub(r",\s*\n\s*", ", ", found[1]) + " }", text) + "\n"


if __name__ == "__main__":
    main(sys.argv[1:])
