package com.nexus.core.common;

import org.springframework.http.HttpStatus;

public class NexusException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public NexusException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public static NexusException notFound(String code, String message) {
        return new NexusException(HttpStatus.NOT_FOUND, code, message);
    }

    public static NexusException conflict(String code, String message) {
        return new NexusException(HttpStatus.CONFLICT, code, message);
    }

    public static NexusException unprocessable(String code, String message) {
        return new NexusException(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }

    public static NexusException preconditionFailed(String code, String message) {
        return new NexusException(HttpStatus.PRECONDITION_FAILED, code, message);
    }

    public static NexusException unauthorized(String code, String message) {
        return new NexusException(HttpStatus.UNAUTHORIZED, code, message);
    }
}
