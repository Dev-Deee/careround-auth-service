package com.dayo.careround.authservice.exception;

import lombok.Getter;

@Getter
public class TooManyAttemptsException extends RuntimeException {
    private final long retryAfterSeconds;

    public TooManyAttemptsException(long retryAfterSeconds) {
        super("Too many wrong passwords. Wait, or log in as usual");
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
