package dev.loyalty.platform.web;

import dev.loyalty.platform.shared.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(DomainFailure.class)
    ResponseEntity<ErrorBody> domain(DomainFailure failure, HttpServletRequest request) {
        return body(failure.httpStatus(), failure.code(), failure.getMessage(), request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorBody> missing(HttpServletRequest request) {
        return body(404, "NOT_FOUND", "Resource was not found", request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorBody> typeMismatch(HttpServletRequest request) {
        return body(400, "BAD_REQUEST", "Request validation failed", request);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ErrorBody> validation(HttpServletRequest request) {
        return body(422, "VALIDATION_ERROR", "Request validation failed", request);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ErrorBody> dataAccess(HttpServletRequest request) {
        return body(503, "SERVICE_UNAVAILABLE", "Dependency unavailable", request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(HttpServletRequest request) {
        return body(500, "INTERNAL_ERROR", "Request failed", request);
    }

    private static ResponseEntity<ErrorBody> body(int status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message, ApiErrorWriter.currentTraceId(request)));
    }

    public record ErrorBody(String code, String message, String traceId) {
    }
}
