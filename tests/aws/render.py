"""Turns the task in infra/aws/backend.yaml into services for Docker Compose, so that the test runs what AWS would.

usage: render.py FOLDER
Writes task.json, which goes into COMPOSE_FILE, and allowed.json, the actions that the backend's role has.
"""

import json
import pathlib
import platform
import re
import sys

import yaml

root = pathlib.Path(__file__).parents[2]
out = pathlib.Path(sys.argv[1])
VALUES = {
    "AWS::Region": "us-east-1", "Programs": "epi-e2e", "Version": "test", "MonthlySpend": "1000",
    "Bucket": "files", "BuildRole": "arn:aws:iam::123456789012:role/build", "RunArchitecture": "X86_64" if platform.machine() == "x86_64" else "ARM_64",
    "ClosedConnector": "closed-connector", "GatewayConnector": "gateway-connector",
    "Database.Endpoint.Address": "database",
    # What the secrets contain
    "DatabasePassword": "database-password", "Token": "e2e" * 20,
    "VaultKey": "not-a-real-key-only-for-this-test-0123456789",
    "Secrets": "# One NAME=value on each line\nANTHROPIC_API_KEY=real-ai-key\n"
               "SERVICE_TOKEN=real-service-value\nGIT_TOKEN_GIT_TEST=real-git-token\n",
}


class Loader(yaml.SafeLoader):
    pass


def function(loader, tag, node):
    if isinstance(node, yaml.ScalarNode):
        text = loader.construct_scalar(node)
        if tag == "Ref":
            return VALUES.get(text, text)
        return re.sub(r"\$\{([^}]+)}", lambda name: VALUES.get(name[1], name[1]), text) if tag == "Sub" else text
    return loader.construct_sequence(node, deep=True)


Loader.add_multi_constructor("!", function)


def load(name):
    return yaml.load((root / "infra/aws" / name).read_text(), Loader)["Resources"]



def service(container):
    mounts = container.get("MountPoints", [])
    # AWS uses the last part of ${Programs}:NAME-${Version}
    name = container["Image"].split(":")[1].removesuffix("-test")
    environment = {item["Name"]: item["Value"] for item in container.get("Environment", [])}
    environment |= {item["Name"]: item["ValueFrom"] for item in container.get("Secrets", [])}
    check = container["HealthCheck"]
    return {
        "image": f"epi-e2e:{name}-test",
        "build": str(root / {"backend": "backend/control-plane", "obfuscator": "backend/obfuscator"}.get(
            name, f"gateway/{name}")),
        "network_mode": "service:task",
        "environment": {key: value.replace("$", "$$") for key, value in environment.items()},
        "volumes": [f"{mount['SourceVolume']}:{mount['ContainerPath']}{':ro' if mount.get('ReadOnly') else ''}"
                    for mount in mounts],
        "stop_grace_period": f"{container.get('StopTimeout', 30)}s",
        # The same check, but more often, to save time.
        "healthcheck": {"test": check["Command"], "interval": "1s", "retries": 120},
        "depends_on": {"task": {"condition": "service_started"}, "database": {"condition": "service_healthy"},
                       "aws": {"condition": "service_healthy"},
                       **{other["ContainerName"]: {"condition": "service_healthy"}
                          for other in container.get("DependsOn", [])}},
    } | ({"command": container["Command"]} if "Command" in container else {})


task = load("backend.yaml")["Task"]["Properties"]
services = {container["Name"]: service(container) for container in task["ContainerDefinitions"]}
services["backend"]["environment"]["EPI_USAGE_INTERVAL"] = "3s"  # as in tests/services/compose.yaml
volumes = {volume["Name"]: {} for volume in task["Volumes"]}
(out / "task.json").write_text(json.dumps({"services": services, "volumes": volumes}, indent=1))

allowed = set()
for statement in load("network.yaml")["Access"]["Properties"]["PolicyDocument"]["Statement"]:
    actions = statement["Action"]
    allowed |= {actions} if isinstance(actions, str) else set(actions)
(out / "allowed.json").write_text(json.dumps(sorted(allowed)))
