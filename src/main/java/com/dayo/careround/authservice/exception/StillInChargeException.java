package com.dayo.careround.authservice.exception;

import lombok.Getter;

import java.util.List;
import java.util.UUID;

/** The account cannot be switched off yet: a ward would be left without a charge nurse. */
@Getter
public class StillInChargeException extends RuntimeException {
    private final List<UUID> wardIds;

    public StillInChargeException(List<UUID> wardIds) {
        this("This nurse is in charge of a ward. Give charge to someone else first", wardIds);
    }

    public StillInChargeException(String message, List<UUID> wardIds) {
        super(message);
        this.wardIds = wardIds;
    }
}
