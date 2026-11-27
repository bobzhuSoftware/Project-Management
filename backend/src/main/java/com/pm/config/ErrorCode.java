package com.pm.config;

/** Machine-readable error identifier returned as {@code code} in every API error body. */
public enum ErrorCode {
    NOT_FOUND,
    BAD_REQUEST,
    CONFLICT,
    COMMAND_FAILED,
    COMMAND_CANCELLED,
    COMMAND_TIMEOUT,
    INTERNAL
}
