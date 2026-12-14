package com.creed.resource.jdbc.web;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Problem details as Boot's own handler writes them, plus WHICH query parameters failed: the default body for a
 * {@code @Valid @ModelAttribute} is only "Invalid request content.". Replaces Boot's handler (it backs off when an
 * application defines a {@link ResponseEntityExceptionHandler}).
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        ProblemDetail body = ex.getBody();
        // parameter -> message, e.g. {"sort": "must match \"id|created|amount\""}; the rejected value is not echoed
        Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream().collect(Collectors.toMap(
                FieldError::getField, e -> String.valueOf(e.getDefaultMessage()), (a, b) -> a + "; " + b,
                TreeMap::new));
        body.setDetail("Invalid query parameters: " + String.join(", ", errors.keySet()));
        body.setProperty("errors", errors);
        return handleExceptionInternal(ex, body, headers, status, request);
    }
}
