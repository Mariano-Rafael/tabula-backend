package com.tabula.tabula_backend.runtime.controller;

import com.tabula.tabula_backend.flow.service.FlowException;
import com.tabula.tabula_backend.identity.service.IdentityException;
import com.tabula.tabula_backend.portfolio.service.PortfolioException;
import com.tabula.tabula_backend.runtime.service.RuntimePreparationException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(basePackageClasses = RuntimeSessionController.class)
public class RuntimeSessionErrorHandler {
    @ExceptionHandler(RuntimePreparationException.class)
    public ProblemDetail runtime(RuntimePreparationException ex) {
        var p = problem(ex.status(), ex.code(), ex.getMessage());
        if (!ex.diagnostics().isEmpty()) p.setProperty("diagnostics", ex.diagnostics());
        return p;
    }
    @ExceptionHandler(FlowException.class)
    public ProblemDetail flow(FlowException ex) { return problem(ex.status(), ex.code(), ex.getMessage()); }
    @ExceptionHandler(PortfolioException.class)
    public ProblemDetail portfolio(PortfolioException ex) { return problem(ex.status(), ex.code(), ex.getMessage()); }
    @ExceptionHandler(IdentityException.class)
    public ProblemDetail identity(IdentityException ex) { return problem(ex.status(), ex.code(), ex.getMessage()); }
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ProblemDetail invalid(Exception ex) { return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Revise os campos enviados."); }
    @ExceptionHandler(DataAccessException.class)
    public ProblemDetail database(DataAccessException ex) { return problem(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_METADATA_UNAVAILABLE", "Metadados indisponíveis; repita com a mesma chave."); }
    private static ProblemDetail problem(HttpStatus status, String code, String message) {
        var p = ProblemDetail.forStatusAndDetail(status, message); p.setProperty("code", code); return p;
    }
}
