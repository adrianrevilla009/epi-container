package dev.epi.controlplane;

import dev.epi.runner.RunnerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The files of a running workspace, for the app's editor. The agent does the work. Its answers are only passed on
 * as JSON, because project code can interfere with it.
 */
@Component
class Editor {

    enum Action { LOOK, READ, COMMITTED, WRITE, CREATE, MOVE, DELETE, LIST, SEARCH, CHANGES }

    /** A text of 2 MB, which JSON can make longer. */
    static final int LARGEST_REQUEST = 16 << 20;
    private static final int LONGEST_PROBLEM = 500;
    private static final Logger log = LoggerFactory.getLogger(Editor.class);

    private final Workspaces workspaces;
    private final JsonMapper json;

    Editor(Workspaces workspaces, JsonMapper json) {
        this.workspaces = workspaces;
        this.json = json;
    }

    /** @param used whether a person did this, and not a page that only looks for news */
    JsonNode edit(String workspace, Action action, byte[] request, boolean used) {
        RunService.Machine machine = workspaces.machine(workspace);
        if (used) {
            machine.session().used();
        }
        JsonNode answer;
        try {
            answer = json.readTree(machine.runner().edit(machine.container(), action.name().toLowerCase(java.util.Locale.ROOT), request));
        } catch (RunnerException | JacksonException e) {
            log.debug("The editor of {} got no answer", workspace, e);
            throw new BadRequestException(String.valueOf(e.getMessage()).contains("404")
                    ? workspace + " was started by an older Epi, without the editor. Stop it and start it again"
                    : "The files of " + workspace + " can't be reached right now");
        }
        if (answer.has("problem")) {
            String problem = answer.path("problem").asString("");
            throw new BadRequestException(problem.substring(0, Math.min(problem.length(), LONGEST_PROBLEM)));
        }
        return answer;
    }
}
