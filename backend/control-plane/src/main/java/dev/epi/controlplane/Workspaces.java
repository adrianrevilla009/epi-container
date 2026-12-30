package dev.epi.controlplane;

import dev.epi.controlplane.RunService.Origin;
import dev.epi.controlplane.RunService.Prepared;
import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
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
    record View(String name, String url, String branch, String runner, long idleSeconds, boolean root, String model,
            List<String> skills, List<String> tools, State state, UUID run, String problem) {}

    private final WorkspaceStore store;
    private final RunStore runStore;
    private final RunService runs;
    private final GitServer git;
    private final Secrets secrets;
    private final EpiProperties.Gateway gateway;
    private final ConfigurationCheck check;
    private final Models models;
    private final Skills skills;
    private final Tools tools;
    private final PrebuildStore prebuilds;
    /** Names that are being started or removed right now. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    Workspaces(WorkspaceStore store, RunStore runStore, RunService runs, GitServer git, Secrets secrets,
            EpiProperties properties, ConfigurationCheck check, Models models, Skills skills,
            Tools tools, PrebuildStore prebuilds) {
        this.store = store;
        this.runStore = runStore;
        this.runs = runs;
        this.git = git;
        this.secrets = secrets;
        this.gateway = properties.gateway();
        this.check = check;
        this.models = models;
        this.skills = skills;
        this.tools = tools;
        this.prebuilds = prebuilds;
    }

    View create(String name, MachineSettings request) {
        MachineSettings.checkedName(name);
        MachineSettings settings = request.checked(runs.runners().keySet(), models, skills, tools);
        if (store.find(name).isPresent()) {
            throw new BadRequestException("There is a workspace '" + name + "' already");
        }
        var workspace = new Workspace(UUID.randomUUID(), name, settings.url(), settings.branch(), settings.runner(),
                settings.idleSeconds(), settings.root(), settings.model(), settings.skills(), settings.tools(), null);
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
                    change.root() == null ? before.root() : change.root(),
                    change.model() == null ? before.model() : change.model(),
                    change.skills() == null ? before.skills() : change.skills(),
                    change.tools() == null ? before.tools() : change.tools())
                    .checked(runs.runners().keySet(), models, skills, tools);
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
                workspace.root(), workspace.model(), workspace.skills(), workspace.tools(), state, run == null ? null : run.id(),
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
        Prepared ready = prepare(workspace.id(), workspace.url(), workspace.branch(), workspace.root(),
                workspace.model(), workspace.skills(), workspace.tools());
        Path content;
        boolean isNew;
        String note = null;
        try {
            Path saved = store.saved(workspace.id()).orElse(null);
            isNew = saved == null;
            if (isNew) {
                var settings = new MachineSettings(workspace.url(), workspace.branch(), workspace.runner(),
                        workspace.idleSeconds(), workspace.root(), workspace.model(), workspace.skills(), workspace.tools());
                String commit = ready.origin().commit();
                PrebuildStore.Taken prebuilt = prebuilds.take(settings, commit).orElse(null);
                content = prebuilt == null ? copy(workspace.id(), workspace.url(), workspace.branch()) : prebuilt.file();
                if (prebuilt != null) {
                    note = "Starting with the project folder that was prebuilt from the newest commit, "
                            + commit.substring(0, 10) + ", at " + prebuilt.prebuild().at().truncatedTo(ChronoUnit.SECONDS);
                } else if (prebuilds.isWanted(settings)) {
                    note = "No prebuilt project folder is ready for the newest commit, " + commit.substring(0, 10)
                            + ", so this start does everything itself";
                }
            } else {
                content = saved;
            }
        } catch (IOException | RuntimeException e) {
            RunService.delete(ready.files());
            throw e;
        }
        runs.startWorkspace(workspace, content, isNew, ready, note);
    }

    /** Reads the newest commit of a repository and says all that is wrong with its files. Starts nothing. */
    ConfigurationCheck.Result check(MachineSettings request) throws IOException {
        // Where a machine would run matters only for the build.
        String runner = request.runner() == null ? runs.runners().keySet().iterator().next() : request.runner();
        MachineSettings settings = new MachineSettings(request.url(), request.branch(), runner, request.idleSeconds(),
                request.root(), request.model(), request.skills(), request.tools())
                .checked(runs.runners().keySet(), models, skills, tools);
        String commit = git.newestCommit(settings.url(), settings.branch(), null);
        Path project = Files.createTempFile("epi-project-", ".tar.gz");
        try {
            git.download(settings.url(), commit, project, null);
            return check.check(commit, project, models.isOwn(settings.model()), settings.skills(), settings.tools());
        } finally {
            RunService.delete(project);
        }
    }

    /** Builds the image and carries out the setup like the start of a workspace, and then destroys the machine. */
    Run tryOut(MachineSettings request) throws IOException {
        MachineSettings settings = request.checked(runs.runners().keySet(), models, skills, tools);
        Prepared ready = prepare(settings);
        return runs.startTrial("check", settings.runner(), content(settings, ready), ready, null);
    }

    /** Throws what the start of a machine with these settings would, without starting anything. */
    void checkStart(MachineSettings settings) throws IOException {
        RunService.delete(prepare(settings).files());
    }

    /**
     * Does the first start of a workspace ahead of time.
     *
     * @param begin gets the commit before anything starts
     * @param keeper gets the project folder if all of the setup succeeded
     */
    Run prebuild(MachineSettings settings, Consumer<String> begin, RunWork.FolderKeeper keeper) throws IOException {
        Prepared ready = prepare(settings);
        Path content = content(settings, ready);
        try {
            String commit = ready.origin().commit();
            // The folder is a copy of the branch, so it must not have moved on in between.
            if (!git.newestCommit(settings.url(), settings.branch(), null).equals(commit)) {
                throw new UnreachableException("The repository got a new commit just now. Try again");
            }
            begin.accept(commit);
        } catch (RuntimeException e) {
            RunService.delete(ready.files());
            RunService.delete(content);
            throw e;
        }
        return runs.startTrial("prebuild", settings.runner(), content, ready, keeper);
    }

    private Prepared prepare(MachineSettings settings) throws IOException {
        return prepare(null, settings.url(), settings.branch(), settings.root(), settings.model(), settings.skills(),
                settings.tools());
    }

    private Path content(MachineSettings settings, Prepared ready) throws IOException {
        try {
            return copy(null, settings.url(), settings.branch());
        } catch (IOException | RuntimeException e) {
            RunService.delete(ready.files());
            throw e;
        }
    }

    /** @param workspace null for a trial, which has only the secrets that are for all */
    private Prepared prepare(UUID workspace, String url, String branch, boolean root, String model, List<String> skills,
            List<String> tools) throws IOException {
        String commit = git.newestCommit(url, branch, workspace);
        String source = url.replaceFirst("\\.git$", "");
        Path project = Files.createTempFile("epi-project-", ".tar.gz");
        try {
            git.download(url, commit, project, workspace);
            String host = URI.create(url).getHost();
            String token = GitServer.tokenName(host);
            // With a token for its server, the machine can fetch and push, through the proxy.
            boolean withToken = gateway.enabled() && secrets.find(token, workspace).isPresent();
            RunPlan plan = runs.planWorkspace(workspace, source, project, root, model, skills, tools,
                    requests -> withToken ? allow(requests, token, host) : requests);
            if (withToken) {
                plan = plan.withEnvironment(Map.of(
                        "GIT_CONFIG_COUNT", "1",
                        "GIT_CONFIG_KEY_0", "credential.https://" + host + ".helper",
                        "GIT_CONFIG_VALUE_0", "!f() { test \"$1\" = get && printf 'username=x-access-token\\npassword=%s\\n' \"$" + token + "\"; }; f"));
            }
            return new Prepared(source, plan, new Origin(url, commit), project);
        } catch (RuntimeException e) {
            RunService.delete(project);
            throw e;
        }
    }

    /** @return a new file with the repository and its history, which the caller deletes */
    private Path copy(UUID workspace, String url, String branch) throws IOException {
        Path content = Files.createTempFile("epi-workspace-", ".tar.gz");
        try {
            git.copy(url, branch, content, workspace);
            return content;
        } catch (RuntimeException e) {
            RunService.delete(content);
            throw e;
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

    /** @return whether the workspace of this name is the one with this id */
    boolean isStill(String name, UUID id) {
        return store.find(name).filter(workspace -> workspace.id().equals(id)).isPresent();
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
