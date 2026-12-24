package com.example.subscription.common.web;

import com.example.subscription.common.BusinessException;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler
    ProblemDetail handle(BusinessException e) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(e.code().httpStatus()), e.getMessage());
        problem.setProperty("code", e.code().name());
        return problem;
    }
}
