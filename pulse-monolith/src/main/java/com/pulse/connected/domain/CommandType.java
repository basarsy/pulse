package com.pulse.connected.domain;

import java.util.Optional;

public enum CommandType {
    LOCK,
    UNLOCK,
    REMOTE_START,
    FLASH_LIGHTS,
    LOCATE,
    CLIMATE_ON,
    CHECK_STATUS;

    /** The command that undoes this one, if there is one: of the two, only the newer counts. */
    public Optional<CommandType> opposite() {
        return switch (this) {
            case LOCK -> Optional.of(UNLOCK);
            case UNLOCK -> Optional.of(LOCK);
            default -> Optional.empty();
        };
    }
}
