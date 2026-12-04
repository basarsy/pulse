package com.pulse.connected.common.exception;

/** The resource's current state doesn't allow the operation (e.g. pausing a completed campaign); the message is shown to the client. */
public class ConflictException extends RuntimeException {
    public ConflictException(String message) {
        super(message);
    }
}
