package com.photogallery.gallery.error;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/** Single place that builds the error JSON shape: RFC 7807 fields plus a stable machine-readable {@code code}. */
public final class Problems {

    private Problems() {}

    public static ProblemDetail of(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setProperty("code", code);
        return problem;
    }
}
