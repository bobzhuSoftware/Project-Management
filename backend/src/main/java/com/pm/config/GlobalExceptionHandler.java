package com.pm.config;

import com.pm.process.CommandCancelledException;
import com.pm.process.CommandFailedException;
import com.pm.process.CommandTimeoutException;
import com.pm.project.ProjectService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps exceptions to {@code {code, error}} bodies; {@code code} is what clients should branch on. */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    public record ApiError(ErrorCode code, String error) {}

    @ExceptionHandler(ProjectService.NotFoundException.class)
    public ResponseEntity<ApiError> handleNotFound(ProjectService.NotFoundException e) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> handleBad(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(CommandFailedException.class)
    public ResponseEntity<ApiError> handleCommandFailed(CommandFailedException e) {
        return error(HttpStatus.CONFLICT, ErrorCode.COMMAND_FAILED, e.getMessage());
    }

    @ExceptionHandler(CommandCancelledException.class)
    public ResponseEntity<ApiError> handleCommandCancelled(CommandCancelledException e) {
        return error(HttpStatus.CONFLICT, ErrorCode.COMMAND_CANCELLED, e.getMessage());
    }

    @ExceptionHandler(CommandTimeoutException.class)
    public ResponseEntity<ApiError> handleCommandTimeout(CommandTimeoutException e) {
        return error(HttpStatus.CONFLICT, ErrorCode.COMMAND_TIMEOUT, e.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> handleConflict(IllegalStateException e) {
        return error(HttpStatus.CONFLICT, ErrorCode.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("Validation failed");
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, msg);
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ApiError> handleRuntime(RuntimeException e) {
        log.error("Unhandled error", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL, e.getMessage());
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, ErrorCode code, String msg) {
        return ResponseEntity.status(status).body(new ApiError(code, msg));
    }
}