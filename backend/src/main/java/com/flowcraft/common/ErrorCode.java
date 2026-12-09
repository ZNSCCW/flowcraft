package com.flowcraft.common;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    BAD_REQUEST(40000, "Invalid request parameters", HttpStatus.BAD_REQUEST),
    UNAUTHORIZED(40100, "Authentication required", HttpStatus.UNAUTHORIZED),
    INVALID_CREDENTIALS(40101, "Invalid username or password", HttpStatus.UNAUTHORIZED),
    FORBIDDEN(40300, "Access denied", HttpStatus.FORBIDDEN),
    NOT_FOUND(40400, "Resource not found", HttpStatus.NOT_FOUND),
    CONFLICT(40900, "Resource already exists", HttpStatus.CONFLICT),
    WORKFLOW_INVALID_GRAPH(42201, "Invalid workflow DAG definition", HttpStatus.UNPROCESSABLE_ENTITY),
    RATE_LIMITED(42900, "Too many requests", HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL_ERROR(50000, "Internal server error", HttpStatus.INTERNAL_SERVER_ERROR);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;

    ErrorCode(int code, String message, HttpStatus httpStatus) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }
}
