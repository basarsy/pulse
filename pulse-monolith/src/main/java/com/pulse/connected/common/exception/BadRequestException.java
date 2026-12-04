package com.pulse.connected.common.exception;

/** The request is well-formed but not allowed by a business rule; the message is shown to the client. */
public class BadRequestException extends RuntimeException {
    public BadRequestException(String message) {
        super(message);
    }
}
