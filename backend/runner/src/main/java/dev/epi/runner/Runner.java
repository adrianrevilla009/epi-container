package dev.epi.runner;

import java.nio.file.Path;
import java.util.List;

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
     * Creates a container with no network and starts the Epi agent in it.
     * If this fails, a container may be left behind; {@link #list()} finds it.
     *
     * @return the container's id, for the other methods
     */
    String create(ContainerSpec spec);

    /** Unpacks a {@code .tar.gz} into the workspace. */
    void upload(String containerId, Path archive);

    /** Runs a command in the workspace and waits for it to end. */
    ExecResult exec(String containerId, Command command, OutputListener output);

    /** Writes the given workspace paths to {@code target} as a {@code .tar.gz}. Missing paths are skipped. */
    void download(String containerId, List<String> paths, long maxBytes, Path target);

    void pause(String containerId);

    void resume(String containerId);

    /** Stops and removes the container. Does nothing if it is already gone. */
    void destroy(String containerId);

    /** All containers that this Epi installation created and that still exist. */
    List<ContainerInfo> list();
}
