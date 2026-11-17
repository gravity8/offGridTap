package com.offgridtap.platform.api;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Turns {@link ApiException} into a status and an error-code header, with an empty body. */
@RestControllerAdvice
public class ApiErrors {

    public static final String HEADER = "X-OffGridTap-Error";

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Void> handle(ApiException e) {
        return ResponseEntity.status(e.status()).header(HEADER, e.code()).build();
    }
}
