package dev.epi.controlplane;

/** The caller asked for something that can't be done. The message is shown to them. */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
