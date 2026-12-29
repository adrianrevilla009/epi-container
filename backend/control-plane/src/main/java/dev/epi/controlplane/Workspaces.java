package dev.epi.controlplane;

import dev.epi.controlplane.RunService.Origin;
import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * Machines that a person works in. A workspace is made from a repository: its newest commit says what
 * to install and what the machine may reach. The project folder is kept from one start to the next.
 */
@Service
class Workspaces {

    enum State { STOPPED, STARTING, RUNNING, STOPPING }

    /** @param run the newest start, or null; {@code problem} says why that one failed */
    record View(String name, String url, String branch, String runner, long idleSeconds, boolean root, State state, UUID run,
            String problem) {}

    private final WorkspaceStore store;
    private final RunStore runStore;
    private final RunService runs;
    private final GitServer git;
    private final Secrets secrets;
    private final EpiProperties.Gateway gateway;
    /** Names that are being started or removed right now. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    Workspaces(WorkspaceStore store, RunStore runStore, RunService runs, GitServer git, Secrets secrets,
            EpiProperties properties) {
        this.store = store;
        this.runStore = runStore;
        this.runs = runs;
        this.git = git;
        this.secrets = secrets;
        this.gateway = properties.gateway();
    }

    View create(String name, MachineSettings request) {
        MachineSettings.checkedName(name);
        MachineSettings settings = request.checked(runs.runners().keySet());
        if (store.find(name).isPresent()) {
            throw new BadRequestException("There is a workspace '" + name + "' already");
        }
        var workspace = new Workspace(UUID.randomUUID(), name, settings.url(), settings.branch(), settings.runner(),
                settings.idleSeconds(), settings.root(), null);
        store.create(workspace);
        return view(workspace);
    }

    /** Changes what is not null, for the next start. The address stays, because the saved project folder came from it. */
    View change(String name, MachineSettings change) {
        if (change.url() != null) {
            throw new BadRequestException("The address of a workspace can't be changed. Create another one");
        }
        return whileStopped(name, before -> {
            var settings = new MachineSettings(before.url(),
                    change.branch() == null ? before.branch() : change.branch(),
                    change.runner() == null ? before.runner() : change.runner(),
                    change.idleSeconds() == null ? before.idleSeconds() : change.idleSeconds(),
                    change.root() == null ? before.root() : change.root()).checked(runs.runners().keySet());
            store.change(before.id(), settings);
            return view(name);
        });
    }

    List<View> all() {
        return store.all().stream().map(this::view).toList();
    }

    View view(String name) {
        return view(required(name));
    }

    private View view(Workspace workspace) {
        Run run = runStore.newestOf(workspace.id()).orElse(null);
        State state = run == null ? State.STOPPED : switch (run.state()) {
            case REQUESTED, PROVISIONING, PREPARING -> State.STARTING;
            case RUNNING -> State.RUNNING;
            case PAUSED, SAVED, COLLECTING, FAILED -> State.STOPPING;
            case DESTROYED -> State.STOPPED;
        };
        return new View(workspace.name(), workspace.url(), workspace.branch(), workspace.runner(), workspace.idleSeconds(),
                workspace.root(), state, run == null ? null : run.id(),
                run != null && run.outcome() != null && run.outcome() != Outcome.SUCCEEDED ? run.reason() : null);
    }

    /** Does nothing if it is running already. */
    View start(String name) throws IOException {
        Workspace workspace = required(name);
        if (!busy.add(name)) {
            return view(workspace);
        }
        try {
            View now = view(workspace);
            if (now.state() == State.STOPPING) {
                throw new BadRequestException(name + " is still stopping. Try again in a moment");
            }
            if (now.state() == State.STOPPED) {
                launch(workspace);
            }
            return view(workspace);
        } finally {
            busy.remove(name);
        }
    }

    private void launch(Workspace workspace) throws IOException {
        String url = workspace.url();
        String commit = git.newestCommit(url, workspace.branch(), workspace.id());
        String source = url.replaceFirst("\\.git$", "");
        Path project = Files.createTempFile("epi-project-", ".tar.gz");
        try {
            git.download(url, commit, project, workspace.id());
            String host = URI.create(url).getHost();
            String token = GitServer.tokenName(host);
            // With a token for its server, the machine can fetch and push, through the proxy.
            boolean withToken = gateway.enabled() && secrets.find(token, workspace.id()).isPresent();
            RunPlan plan = runs.planWorkspace(workspace.id(), source, project, workspace.root(), requests -> withToken ? allow(requests, token, host) : requests);
            if (withToken) {
                plan = plan.withEnvironment(Map.of(
                        "GIT_CONFIG_COUNT", "1",
                        "GIT_CONFIG_KEY_0", "credential.https://" + host + ".helper",
                        "GIT_CONFIG_VALUE_0", "!f() { test \"$1\" = get && printf 'username=x-access-token\\npassword=%s\\n' \"$" + token + "\"; }; f"));
            }
            Path saved = store.saved(workspace.id()).orElse(null);
            Path content = saved;
            if (content == null) {
                content = Files.createTempFile("epi-workspace-", ".tar.gz");
                try {
                    git.copy(url, workspace.branch(), content, workspace.id());
                } catch (RuntimeException e) {
                    RunService.delete(content);
                    throw e;
                }
            }
            runs.startWorkspace(workspace, source, content, saved == null, plan,
                    new Origin(url, commit));
        } finally {
            RunService.delete(project);
        }
    }

    private static EpiConfig.Requests allow(EpiConfig.Requests requests, String token, String host) {
        var secretsAndToken = new ArrayList<>(requests.secrets());
        secretsAndToken.add(new EpiConfig.Secret(token, host));
        return new EpiConfig.Requests(requests.ai(), requests.network(), secretsAndToken);
    }

    View stop(String name) {
        Workspace workspace = required(name);
        runStore.newestOf(workspace.id()).filter(run -> run.state() != RunState.DESTROYED)
                .ifPresent(run -> runs.stop(run.id()));
        return view(workspace);
    }

    /** Removes the workspace and what was saved of it. */
    void delete(String name) {
        whileStopped(name, workspace -> {
            store.delete(workspace.id());
            return null;
        });
    }

    /** Does something that a start must not meet halfway. */
    private <T> T whileStopped(String name, Function<Workspace, T> action) {
        required(name);
        if (!busy.add(name)) {
            throw new BadRequestException(name + " is starting. Stop it first");
        }
        try {
            Workspace workspace = required(name);
            if (view(workspace).state() != State.STOPPED) {
                throw new BadRequestException(name + " is running. Stop it first");
            }
            return action.apply(workspace);
        } finally {
            busy.remove(name);
        }
    }

    UUID id(String name) {
        return required(name).id();
    }

    /** @return the machine of a running workspace */
    RunService.Machine machine(String name) {
        View now = view(name);
        return (now.run() == null ? java.util.Optional.<RunService.Machine>empty() : runs.machine(now.run()))
                .orElseThrow(() -> new BadRequestException(name + " is not running"));
    }

    private Workspace required(String name) {
        return store.find(name).orElseThrow(() -> new BadRequestException("There is no workspace '" + name + "'"));
    }
}
