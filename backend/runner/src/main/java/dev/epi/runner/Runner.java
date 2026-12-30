package dev.epi.runner;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Creates and destroys containers in one place, such as local Docker or a cloud.
 * Every implementation must pass {@code RunnerContract} in the tests.
 *
 * <p>All methods throw {@link RunnerException} when the operation fails.
 */
public interface Runner {

    /** The name used in {@code epi run --on NAME}. */
    String name();

    /**
     * Builds an image, unless there already is one with the same key.
     *
     * @return the image's name, for {@link ContainerSpec#image()}
     */
    String build(ImageBuild build, OutputListener output);

    /**
     * Creates a container and starts the Epi agent in it. The container can reach nothing,
     * or only the gateway if the spec says so.
     * If this fails, parts may be left behind; {@link #list()} finds them.
     *
     * @return the container's id, for the other methods
     */
    String create(ContainerSpec spec);

    /** @return how long a container can exist at most, if the place has a limit of its own */
    default Optional<Duration> longestLifetime() {
        return Optional.empty();
    }

    /** Unpacks a {@code .tar.gz} into the workspace. */
    void upload(String containerId, Path archive);

    /** Runs a command in the workspace and waits for it to end. */
    ExecResult exec(String containerId, Command command, OutputListener output);

    /** Writes the given workspace paths to {@code target} as a {@code .tar.gz}. Missing paths are skipped. */
    void download(String containerId, List<String> paths, long maxBytes, Path target);

    /** Writes the whole workspace to {@code target}, in a form that {@link #upload} accepts. */
    void saveWorkspace(String containerId, long maxBytes, Path target);

    /**
     * Connects to the Epi agent's program for a person: {@code ssh}, which speaks SSH,
     * {@code attach NAME}, which shows the terminal of that name and takes its frames, or
     * {@code preview PORT}, which takes HTTP requests for a web app in the container.
     */
    default Connection connect(String containerId, List<String> agentArguments, Connection.Listener listener) {
        throw new RunnerException("Connecting to a container is not supported on " + name() + " yet");
    }

    /** @return the container of a run, if it still exists and can be reached */
    default Optional<String> find(UUID run) {
        return Optional.empty();
    }

    /** How long nothing has been typed or printed in any terminal of the container. */
    Duration idleTerminals(String containerId);

    /** The ports of the container on which something listens that {@code preview} can reach. */
    List<Integer> ports(String containerId);

    /** How much of its CPU, memory and disk the container uses. */
    Consumption consumption(String containerId);

    /** Whether each container has a disk for itself, and not a part of one that it shares with others. */
    default boolean hasOwnDisks() {
        return false;
    }

    /**
     * Does something with the files of the workspace for a person's editor.
     *
     * @param action such as {@code read}; the agent knows them
     * @param request JSON, as the agent expects it
     * @return JSON, which has a {@code problem} if the agent refused
     */
    byte[] edit(String containerId, String action, byte[] request);

    void pause(String containerId);

    void resume(String containerId);

    /** Removes everything that exists for a run. Does nothing if it is already gone. */
    void destroy(UUID run);

    /** All runs of this Epi installation for which anything still exists. */
    Set<UUID> list();
}
