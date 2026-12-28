package dev.epi.controlplane;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import tools.jackson.databind.json.JsonMapper;

/**
 * On AWS the gateway has the same address as the backend. AWS chooses it at each start, and containers
 * there can't look up names, so they are given the address itself.
 */
final class TaskAddress {

    /** AWS puts an address into this variable that describes the running program. */
    private static final String METADATA = "ECS_CONTAINER_METADATA_URI_V4";

    private TaskAddress() {}

    /** @param address host and port, or only {@code :port} for the address of this task */
    static String complete(String address) {
        return address.startsWith(":") ? own(URI.create(System.getenv(METADATA))) + address : address;
    }

    static String own(URI metadata) {
        try (var http = HttpClient.newHttpClient()) {
            String answer = http.send(HttpRequest.newBuilder(metadata).build(), BodyHandlers.ofString()).body();
            return new JsonMapper().readTree(answer).at("/Networks/0/IPv4Addresses/0").asString();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not find out this task's address", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
