package dev.epi.schema;

import java.util.List;

/** A project file is wrong. Each problem is one sentence that a person can act on. */
public class InvalidConfigException extends RuntimeException {

    private final String file;
    private final List<String> problems;

    public InvalidConfigException(String file, List<String> problems) {
        super(file + ": " + String.join("; ", problems));
        this.file = file;
        this.problems = List.copyOf(problems);
    }

    public String file() {
        return file;
    }

    public List<String> problems() {
        return problems;
    }
}
