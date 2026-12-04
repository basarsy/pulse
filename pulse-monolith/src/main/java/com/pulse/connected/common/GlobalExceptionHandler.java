package com.pulse.connected.common;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.pulse.connected.common.dto.ErrorResponse;
import com.pulse.connected.common.exception.BadRequestException;
import com.pulse.connected.common.exception.ConflictException;
import com.pulse.connected.common.exception.DuplicateResourceException;
import com.pulse.connected.common.exception.RateLimitExceededException;
import com.pulse.connected.common.exception.ResourceNotFoundException;
import com.pulse.connected.common.exception.ThrottledException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Maps exceptions to {@link ErrorResponse} bodies. Spring MVC's own exceptions (bad path variable,
 * wrong method or content type, missing parameter, unknown route, ...) keep the status the base
 * class gives them; only the body is ours. Anything unexpected, including a stray
 * IllegalArgumentException or IllegalStateException, is a logged 500 whose message never reaches
 * the client: business rules throw {@link BadRequestException} or {@link ConflictException}.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Someone else changed the resource meanwhile (e.g. a command completed while being cancelled). */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleConcurrentModification(OptimisticLockingFailureException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.CONFLICT, "The resource was changed concurrently. Reload it and try again.");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    /**
     * A unique (or other) constraint rejected the write, e.g. two registrations of the same email or
     * VIN racing past the service's existence check. The client sent data that clashes with stored
     * data: 409, without the constraint or SQL details.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolation(DataIntegrityViolationException ex) {
        log.warn("Write rejected by a database constraint: {}", ex.getMostSpecificCause().getMessage());
        ErrorResponse response = ErrorResponse.of(HttpStatus.CONFLICT, "The request conflicts with existing data.");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleResourceNotFound(ResourceNotFoundException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.NOT_FOUND, ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    @ExceptionHandler(DuplicateResourceException.class)
    public ResponseEntity<ErrorResponse> handleDuplicateResource(DuplicateResourceException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.CONFLICT, ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ErrorResponse> handleRateLimitExceeded(RateLimitExceededException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    /** 429 with Retry-After: whole seconds until the failure window ends. */
    @ExceptionHandler(ThrottledException.class)
    public ResponseEntity<ErrorResponse> handleThrottled(ThrottledException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfter().toSeconds()))
                .body(response);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ErrorResponse> handleBadRequest(BadRequestException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.BAD_REQUEST, ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ErrorResponse> handleConflict(ConflictException ex) {
        ErrorResponse response = ErrorResponse.of(HttpStatus.CONFLICT, ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    /**
     * A body that can't be read into the request type (wrong JSON type, number out of range,
     * malformed JSON) is the client's mistake: 400 naming the field, not a 500.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        List<String> details = List.of();
        if (ex.getCause() instanceof JsonMappingException mapping) {
            String field = mapping.getPath().stream()
                    .map(JsonMappingException.Reference::getFieldName)
                    .filter(Objects::nonNull)
                    .collect(Collectors.joining("."));
            if (!field.isEmpty()) {
                details = List.of(field + ": invalid value");
            }
        }
        log.debug("Unreadable request body: {}", ex.getMessage());
        return body(HttpStatus.BAD_REQUEST, headers, "Malformed request body", details);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        List<String> details = ex.getBindingResult().getAllErrors().stream()
                .map(error -> {
                    if (error instanceof FieldError fieldError) {
                        return fieldError.getField() + ": " + fieldError.getDefaultMessage();
                    }
                    return error.getDefaultMessage();
                })
                .collect(Collectors.toList());
        return body(HttpStatus.BAD_REQUEST, headers, "Validation failed", details);
    }

    /** E.g. {@code /vehicles/not-a-uuid}: names the parameter, never the target type or converter. */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers,
                                                        HttpStatusCode status, WebRequest request) {
        String name = ex instanceof MethodArgumentTypeMismatchException mismatch ? mismatch.getName() : ex.getPropertyName();
        String message = name != null ? "Invalid value for parameter '" + name + "'" : "Invalid parameter value";
        return body(status, headers, message, null);
    }

    /**
     * Every other Spring MVC exception ends here with its proper status (a 405 keeps its Allow
     * header, a 415 its Accept header) and the status's reason phrase as the message.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        if (request instanceof ServletWebRequest servletRequest
                && servletRequest.getResponse() != null && servletRequest.getResponse().isCommitted()) {
            log.warn("Response already committed, ignoring: {}", ex.toString());
            return null;
        }
        if (statusCode.is5xxServerError()) {
            log.error("Request failed with status {}", statusCode.value(), ex);
        }
        return body(statusCode, headers, reasonPhrase(statusCode), null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(Exception ex) {
        // Internal details (SQL, class names, stack info) are logged, never returned to clients.
        log.error("Unhandled exception", ex);
        ErrorResponse response = ErrorResponse.of(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    private static ResponseEntity<Object> body(HttpStatusCode statusCode, HttpHeaders headers, String message, List<String> details) {
        ErrorResponse response = new ErrorResponse(statusCode.value(), reasonPhrase(statusCode), message, LocalDateTime.now(), details);
        return ResponseEntity.status(statusCode).headers(headers).body(response);
    }

    private static String reasonPhrase(HttpStatusCode statusCode) {
        HttpStatus status = HttpStatus.resolve(statusCode.value());
        return status != null ? status.getReasonPhrase() : String.valueOf(statusCode.value());
    }
}
